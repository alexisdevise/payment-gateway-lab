# ADR-0006 — Azure target infrastructure (Terraform, AKS, managed PaaS)

- Status: accepted (offline lab: validated with `terraform validate` / `terraform test` and `helm template`, never applied)
- Date: 2026-11-27

## Context
The payment API is a zero-trust blind proxy ([ADR-0002](./0002-zero-trust-consumer-data.md)): it handles PSP tokens,
encrypted consumer payloads, an AES key shared with consumer apps and API key hashes. Running it on Azure must not
create new places where those secrets or the payment data can leak, and PSPs usually allowlist the IP addresses
their merchants call from. The target also has to be reproducible per environment and reviewable before apply.

## Decision
1. **Only the application runs in AKS.** PostgreSQL Flexible Server, Key Vault and ACR are managed PaaS outside the
   cluster: backups, PITR, HA and patching belong to Azure, and the cluster stays stateless (recreate / blue-green).
2. **Private by default.** Postgres is injected in a delegated subnet with a private DNS zone; Key Vault and ACR
   (Premium in prod) use Private Endpoints; NSGs allow 5432 and 443 only from the AKS node subnet (and the prod
   runner subnet), then deny. The prod AKS API server is private with run command disabled; dev is public but
   filtered by mandatory authorized IP ranges. Every IP allowlist (API server, Key Vault, runner CIDRs) rejects
   malformed CIDRs and prefixes wider than IPv4 /8 or IPv6 /32 (so `0.0.0.0/0`, `0.0.0.0/1`, `::/0`...).
3. **Fixed egress.** All outbound traffic from AKS leaves through a NAT Gateway with a static public IP, the one
   given to PSPs for their allowlists.
4. **No secrets in the Terraform state.** The Postgres admin password is an `ephemeral` value sent only to
   write-only attributes, and stored in a **separate admin Key Vault** on which the app identity has no role.
   Application secrets (AES key, API key hashes, least-privilege DB roles) are created out of band.
5. **Workload Identity + External Secrets.** ESO reads Key Vault with a federated managed identity and recreates
   the `payment-secrets` Secret with the same keys as the local `kind` setup, so the Deployment does not change
   between environments. The app connects to Postgres with a `payment_app` DML-only role.
6. **One stack, one folder and one state per environment.** `stacks/payment` composes the modules once;
   `envs/dev` and `envs/prod` only hold values, backend (one state container per env) and provider.
7. **CI split between plan and apply, with OIDC.** PRs run static checks and a dev-only, read-only plan
   (`-refresh=false`, no Key Vault access). On main, each environment has a saved plan published in the run summary,
   then an apply of exactly that plan; prod apply sits behind a protected GitHub environment with required reviewers.
   No client secret anywhere; every action is pinned by commit SHA.

## Consequences
- + A leaked Terraform state or plan does not reveal the Postgres admin password or application secrets.
- + PSP allowlisting is stable; data-plane access to the database and vaults never crosses the internet in prod.
- + Environments differ only by values, and `terraform test` (mock providers) checks each environment's posture
  offline, including mutation-tested assertions on the prod settings.
- − Residual risk: the **prod-plan** identity can read the prod Key Vaults (refresh needs it), so it can read the
  Postgres admin password; it is restricted to `main` through the `prod-plan` environment.
- − Residual risk: until the Helm migration Job is validated app-side, **migrator credentials live in the app pods**
  (Flyway runs at app startup with `payment_migrator`).
- − Residual risk: the app identity has **Key Vault Secrets User at vault scope** on the main vault, so it can read
  every secret there, `DB-MIGRATOR-*` included, even in Job mode: the Job mode isolates the Kubernetes objects
  (Secret, ServiceAccount), not the Azure permissions.
- − Residual risk: Container Insights env var collection is blocked **per container** by the chart
  (`AZMON_COLLECT_ENV=false`); the cluster-wide `container-azm-ms-agentconfig` ConfigMap is a **manual step**
  (`deploy/k8s/addons/azure-monitor-agentconfig.yml`), not applied by Terraform or Helm.
- − Residual risk: the second federated subject (`payment-migrations-eso`, for the migrations SecretStore) is one
  more Kubernetes ServiceAccount able to obtain tokens for the app identity.
- − Residual risk: the **dev Key Vault firewall is `Allow`** (GitHub-hosted runners have changing IPs); protection
  relies on Entra ID + RBAC only.
- − Residual risk: dev uses **GitHub-hosted runners**; prod requires **ephemeral (JIT) self-hosted runners** in a
  runner group restricted to this repository and workflow. On a personal repository (no runner groups) prod jobs
  must not run on self-hosted runners.
- − More moving parts than a single PaaS (Container Apps): justified here by Helm, network policies and fine-grained
  network control, at the cost of AKS operations.

## Next steps (not done yet)
- Spring `azure` profile (keys and consumers declared outside `local`), so prod no longer starts without profile.
- Secrets mounted as files and read with Spring `configtree:` instead of environment variables.
- Passwordless Postgres: Entra ID principal for the app identity (`pgaadauth_create_principal`) + JDBC
  `azure-identity-extensions`, then drop `DB-PASSWORD`.
- `sslmode=verify-full` with the Azure root CA shipped in the image.
- FQDN-based egress to the PSPs only (Cilium `toFQDNs` or Azure Firewall in the hub).
- Image signing (Notation) and verification at admission (Ratify + Azure Policy).
