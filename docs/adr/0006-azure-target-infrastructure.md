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
- + Migrations run in a Helm hook Job (`payment.migrate-only`: DataSource + Flyway only, exit 0/1, tested with
  Testcontainers and on kind): the app pods start with Flyway disabled and never hold the DDL credentials.
- + Secrets reach the app as read-only files (Spring config tree), not environment variables: nothing for Container
  Insights env collection to leak, even if the cluster-wide agent ConfigMap is missing.
- − Residual risk: the app identity has **Key Vault Secrets User at vault scope** on the main vault, so it can read
  every secret there, `DB-MIGRATOR-*` included, even in Job mode: the Job mode isolates the Kubernetes objects
  (Secret, ServiceAccount), not the Azure permissions.
- − Residual risk: the cluster-wide `container-azm-ms-agentconfig` ConfigMap (no env var collection) is a **manual
  step**; since secrets are files now, it is defense in depth only (with `AZMON_COLLECT_ENV=false` per container).
- − Residual risk: the second federated subject (`payment-migrations-eso`, for the migrations SecretStore) is one
  more Kubernetes ServiceAccount able to obtain tokens for the app identity.
- − Moving a database from profile `local` to `azure` is not supported: the applied repeatable seed migration is
  missing in `azure`, so Flyway validation fails. A fresh database is required (no `ignore-migration-patterns`).
- − Secret rotation / revocation needs a pod restart (`kubectl rollout restart` after the External Secrets refresh,
  or Reloader): the app reads its secret files at startup.
- − Residual risk: the **dev Key Vault firewall is `Allow`** (GitHub-hosted runners have changing IPs); protection
  relies on Entra ID + RBAC only.
- − Residual risk: dev uses **GitHub-hosted runners**; prod requires **ephemeral (JIT) self-hosted runners** in a
  runner group restricted to this repository and workflow. On a personal repository (no runner groups) prod jobs
  must not run on self-hosted runners.
- − More moving parts than a single PaaS (Container Apps): justified here by Helm, network policies and fine-grained
  network control, at the cost of AKS operations.

Key Vault secret naming for the app vault: `DB-USER` / `DB-PASSWORD` (role `payment_app`),
`DB-MIGRATOR-USER` / `DB-MIGRATOR-PASSWORD`, one `PAYMENT-CRYPTO-KEY-<keyId>` per AES key (e.g.
`PAYMENT-CRYPTO-KEY-dev-2026-11`, mapped to the Secret key / file `payment.crypto.keys.dev-2026-11`, so rotation is
"add a secret"), `API-KEY-SHA256-<CONSUMER>`. Consumers (id, channel, merchant) are chart values, not secrets.

## Done since the first version
- Spring profile `azure` (no seed, no dev CORS); keys and consumers come from the config tree and chart values.
- Secrets mounted as files and read with Spring `configtree:` instead of environment variables.
- Actuator on a separate port (8081), reachable only by the kubelet probes and the monitoring namespaces.
- `sslmode=verify-full` supported by the chart (`postgres.tls.caConfigMap`, CA bundle provided by the platform).
- Migrate-only mode and Helm migrations Job, verified.

## Next steps (not done yet)
- Passwordless Postgres: Entra ID principal for the app identity (`pgaadauth_create_principal`) + JDBC
  `azure-identity-extensions`, then drop `DB-PASSWORD`.
- Provision the Azure Postgres CA bundle ConfigMap and turn `postgres.tls.caConfigMap` on by default.
- FQDN-based egress to the PSPs only (Cilium `toFQDNs` or Azure Firewall in the hub).
- Image signing (Notation) and verification at admission (Ratify + Azure Policy).
