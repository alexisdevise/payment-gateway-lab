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
5. **Workload Identity + External Secrets, two identities.** ESO reads Key Vault with its own federated managed
   identity (`id-<env>-eso`, ServiceAccounts `payment-eso` and `payment-migrations-eso`, on which no pod runs) and
   recreates the `payment-secrets` Secret with the same file names as the local `kind` setup. The app has a separate
   identity (`id-<env>-app`, ServiceAccount `payment-app`) with **no Key Vault role**: it connects to Postgres with an
   Entra ID token (passwordless), as a role that is a member of the DML-only `payment_app` role.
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
- − Residual risk: the **ESO identity** has **Key Vault Secrets User at vault scope** on the main vault, so it can
  read every secret there, `DB-MIGRATOR-*` included, even in Job mode: the Job mode isolates the Kubernetes objects
  (Secret, ServiceAccount), not the Azure permissions. The app pods no longer hold that identity (see Done).
- − Residual risk: the cluster-wide `container-azm-ms-agentconfig` ConfigMap (no env var collection) is a **manual
  step**; since secrets are files now, it is defense in depth only (with `AZMON_COLLECT_ENV=false` per container).
- − Residual risk: two Kubernetes ServiceAccounts (`payment-eso`, `payment-migrations-eso`) can obtain tokens for
  the ESO identity. Pods, TokenRequests (except by the ESO controller) and legacy token Secrets for them are refused
  at admission (`deploy/k8s/policies/eso-serviceaccounts-vap.yml`), but anyone allowed to create an `ExternalSecret`
  or a `SecretStore` in the `payment` namespace still reads the vault through ESO: namespace RBAC is part of the Key
  Vault boundary.
- − Moving a database from profile `local` to `azure` is not supported: the applied repeatable seed migration is
  missing in `azure`, so Flyway validation fails. A fresh database is required (no `ignore-migration-patterns`).
- − Secret rotation / revocation needs a pod restart (`kubectl rollout restart` after the External Secrets refresh,
  or Reloader): the app reads its secret files at startup.
- − Residual risk: the **dev Key Vault firewall is `Allow`** (GitHub-hosted runners have changing IPs); protection
  relies on Entra ID + RBAC only.
- − Residual risk: dev uses **GitHub-hosted runners**; prod requires **ephemeral (JIT) self-hosted runners** in a
  runner group restricted to this repository and workflow. On a personal repository (no runner groups) prod jobs
  must not run on self-hosted runners.
- − Residual risk: **FQDN egress filtering is DNS-based** (Cilium `toFQDNs`). An IP learned from an allowed name
  stays allowed for its TTL; when a PSP sits behind a CDN, other sites sharing those IPs are reachable during that
  time (no SNI / Host check). DNS lookups are limited to the PSP names, the Postgres host, opt-in cluster names and an
  explicit extra list (the plain NetworkPolicy no longer allows port 53 in that mode), which limits DNS
  exfiltration to those zones. Names and patterns under known multi-tenant domains (`core.windows.net`,
  `cloudfront.net`, `co.uk`...) are refused, but that list is hand-written, not the public suffix list.
- − Residual risk: **the filtering applies to pods only.** Nodes, `hostNetwork` pods and privileged pods have open
  outbound access through the NAT Gateway, whose IP is the one the PSPs allowlist. The only mitigation today is the
  Pod Security Admission `restricted` label on the namespace, a manual prerequisite. Closing this needs Azure
  Firewall (see Next steps).
- − **ACNS is a paid AKS feature** (billed per node and hour), enabled in dev and prod so that both run the same
  egress policy; the ACNS observability part (Hubble) is not enabled.
- − More moving parts than a single PaaS (Container Apps): justified here by Helm, network policies and fine-grained
  network control, at the cost of AKS operations.

Key Vault secret naming for the app vault: `DB-MIGRATOR-USER` / `DB-MIGRATOR-PASSWORD` (`DB-USER` /
`DB-PASSWORD` of role `payment_app` only with `db_passwordless = false`, not used by the environments), one `PAYMENT-CRYPTO-KEY-<keyId>` per AES key (e.g.
`PAYMENT-CRYPTO-KEY-dev-2026-11`, mapped to the Secret key / file `payment.crypto.keys.dev-2026-11`, so rotation is
"add a secret"), `API-KEY-SHA256-<CONSUMER>`. Consumers (id, channel, merchant) are chart values, not secrets.

## Done since the first version
- Spring profile `azure` (no seed, no dev CORS); keys and consumers come from the config tree and chart values.
- Secrets mounted as files and read with Spring `configtree:` instead of environment variables.
- Actuator on a separate port (8081), reachable only by the kubelet probes and the monitoring namespaces.
- `sslmode=verify-full` supported by the chart (`postgres.tls.caConfigMap`, CA bundle provided by the platform).
- Migrate-only mode and Helm migrations Job, verified.
- FQDN-based egress to the PSPs only: AKS Advanced Container Networking Services security
  (`network_profile.advanced_networking.security_enabled`, azurerm >= 4.45; the Cilium dataplane requirement is
  enforced by the AKS API, the module precondition is only a tripwire for a future refactor) and a chart
  `CiliumNetworkPolicy` with `toFQDNs` on 443/TCP. When it is on, the plain NetworkPolicy
  no longer renders the `0.0.0.0/0:443` rule (Kubernetes and Cilium policies are a union of allows). Required in
  prod by the chart's `strict` flag (non-empty list, no reserved or example name, patterns only with
  `allowPatterns`, no multi-tenant domain); `strict` also carries every other prod guard and requires
  `image.requireDigest`. The list is driven by the PSP
  connectors: today the only PSP (`SANDBOX`) is simulated in-process, so the app calls no external host, the dev list
  is empty and the prod list must be filled with the real PSP API hosts before deployment. The sandbox connector
  also has an HTTP transport (`payment.psp.sandbox.mode=http`, default `simulated`): when a sandbox stub is deployed
  for dev, its host joins the dev FQDN list (443/TCP, https required by the app outside localhost) and its API key
  file is mounted from Key Vault through ESO like the other secrets. No Helm or Terraform change was made for it
  yet: the chart still runs the simulated mode. Same for the second connector `acquirer_b` (ADR-0007,
  `payment.psp.acquirer-b.enabled`, default `false`): when it is deployed, its API host joins the FQDN list of the
  environment (443/TCP) and its signing secret file is mounted from Key Vault through ESO; nothing changed in the
  chart or in Terraform in that batch.

- **Passwordless Postgres for the app** (`db_passwordless`, default `true`; chart `postgres.auth: entra`, required
  by `strict`). Dedicated user-assigned identity `id-<env>-app`, federated with
  `system:serviceaccount:payment:payment-app` and the AKS OIDC issuer, with no Key Vault role; ESO moved to its own
  identity and ServiceAccount (the chart refuses equal client ids or ServiceAccounts). Entra administrator of the
  server: **one group** per environment (`postgres_entra_admin_group`, DBA / platform team), not the CI apply
  identity (it would then hold a standing DDL path to the payment data) and never a workload identity
  (postconditions on both identities). `sql/002-app-entra-principal.sql`, run by that group:
  `pgaadauth_create_principal_with_oid` (role bound to the identity object id), `GRANT payment_app ... WITH INHERIT
  TRUE, SET FALSE` (membership rather than copied grants, so the default privileges on tables created later by
  `payment_migrator` still apply), then `payment_app` becomes `NOLOGIN` without password; verified on a local
  PostgreSQL 16 with a stubbed `pgaadauth`. The app JDBC URL names the pgjdbc plugin
  `AzurePostgresqlAuthenticationPlugin` of `com.azure:azure-identity-extensions` (pinned, runtime scope; not the
  Spring Cloud Azure starters), `DB_USER` is the principal name (ConfigMap), there is no `DB_PASSWORD` file nor
  Key Vault entry, `AZURE_TOKEN_CREDENTIALS=WorkloadIdentityCredential` restricts `DefaultAzureCredential`, and
  `login.microsoftonline.com` is added to the app's DNS and 443 FQDN rules (Workload Identity needs no IMDS). Tested
  without Entra ID: a Testcontainers PostgreSQL with cleartext password auth and a test `TokenCredential` plugged in
  through the plugin property `azure.tokenCredentialProviderClassName`.
  - − Residual risk: **password authentication stays enabled** on the server (`password_auth_enabled = true`): the
    migrator (`payment_migrator`, Flyway Job, `DB-MIGRATOR-PASSWORD`) and the local admin `pgadmin` (bootstrap,
    break-glass when Entra ID is down) still need it, so `PG-ADMIN-PASSWORD` stays in Terraform and readable by the
    plan identities.
  - − **Token lifetime and the pool.** The token is only checked when a connection opens: open connections outlive
    their token, new ones need a fresh token. The plugin caches the credential (static `CachingTokenCredentialProvider`)
    and `azure-identity` reuses the MSAL-cached token until 5 minutes before expiry (`REFRESH_OFFSET`), then gets
    a new one on the next connection; there is no background refresh. Hikari `maxLifetime` is set to 30 min in
    the `azure` profile (Hikari's default, made explicit): it bounds how long a disabled or dropped principal keeps
    access through pooled connections (the token lifetime itself is to be measured at the first deployment).
  - − **Entra ID outage = database outage** for the app: open connections keep working until recycled (at most
    30 min), new connections fail. No password fallback, by design.
  - TLS: `postgres.auth: entra` requires `postgres.tls.caConfigMap` (`sslmode=verify-full`) in every environment:
    the token is a cleartext password inside TLS, and without certificate checks a man in the middle in the VNet
    would capture and replay it until its `exp`.
  - The Flyway history is revoked from `payment_app` by an `afterMigrate` callback run by the migrator (table owner)
    on every migration, so it no longer depends on the order of the SQL scripts and the first install.
  - azure-identity calls Entra ID through the JDK `java.net.http` client (`azure-core-http-jdk-httpclient`):
    `azure-core-http-netty` is excluded, so no Netty / Reactor Netty (no version mix with the Spring Boot BOM, no
    native library); the MSAL cache persistence (JNA) is excluded too. `azure-core-http-jdk-httpclient` must stay
    aligned on the `azure-core` version of azure-identity. `AzureIdentityHttpStackTest` checks that it is the only
    `HttpClientProvider` and that the HTTP stack works, not every code path. The local test hook
    (`TokenCredentialProvider`) is an internal API of the library and may change on upgrade.
  - − Token replay window: a captured token stays valid until its own `exp` (Workload Identity tokens may last up to
    about 24 h; to be measured, `exp - iat`, at the first deployment), whatever Hikari `maxLifetime` is.
  - − `login.microsoftonline.com` is multi-tenant: an app pod can obtain tokens from, and send data to, **any**
    Entra tenant through it (exfiltration channel the FQDN filter cannot see). Mitigation: Tenant Restrictions v2
    (backlog).
  - − Anyone who can create an `ExternalSecret` or a `SecretStore` in namespace `payment` reads the whole app vault
    through ESO: the real Key Vault boundary is RBAC on that namespace (CI deployer only, see below). Pods, token
    requests and legacy token Secrets for the ESO ServiceAccounts are refused at admission.
  - − The "workload identity is not an Entra admin" postconditions compare object ids: they do not see an identity
    that is a (nested) member of the admin group.
  - − Unverified without a real cluster: the exact Entra ID host set used by MSAL (only `login.microsoftonline.com`
    is allowed; another alias would get `REFUSED`), the webhook injection, and the `pgaadauth` call itself.

- **Admission guard on the ESO ServiceAccounts** ([deploy/k8s/policies/eso-serviceaccounts-vap.yml](../../deploy/k8s/policies/eso-serviceaccounts-vap.yml),
  ValidatingAdmissionPolicy v1, no Kyverno): in namespace `payment`, refuses a pod running as `payment-eso` or
  `payment-migrations-eso` (`serviceAccountName` or the deprecated `serviceAccount`), a TokenRequest for them by
  anyone but the ESO controller (`system:serviceaccount:external-secrets:external-secrets`, to adapt to the ESO
  install), and a legacy `kubernetes.io/service-account-token` Secret bound to them. Cluster-scoped, applied by the
  platform group, not by the chart. Verified on a local Kubernetes 1.36 (binding on a scratch namespace): every
  refused case, plus a Deployment whose pods are refused, the ESO controller token allowed (impersonation) and an
  intruder with RBAC on `serviceaccounts/token` refused.
- **Kubernetes RBAC limited to two principals** (Azure RBAC for Kubernetes, `local_account_disabled`): the platform
  group (`aks_cluster_admin_group_object_id`, RBAC Cluster Admin) and the CI deployer
  (`aks_namespace_deployer_principal_id`, RBAC Admin scoped to `<cluster id>/namespaces/payment`), both with Cluster
  User Role for the kubeconfig. The deployer has no right on cluster-scoped objects, so it cannot remove the
  admission policy, provided it is neither the platform group itself nor a member of it.
  - − The variable validation only checks that the two object ids differ. It does not see a deployer that is a
    (nested) member of the platform group, which would inherit RBAC Cluster Admin. This is the same limit as the
    Entra-admin postconditions above.
  - − The deployer still reads every secret of the namespace and the whole app vault (it creates the
    `ExternalSecret`s): it is a high-value identity, its federated credential must stay bound to a protected GitHub
    environment.
  - − Unverified without a real cluster: that the built-in "RBAC Admin" role at namespace scope covers the CRDs
    used by the chart (ExternalSecret, SecretStore, CiliumNetworkPolicy), and that the ESO controller username
    matches the AKS install.

## Next steps (not done yet)
- With the API ingress: set `server.forward-headers-strategy: native` and `server.tomcat.remoteip.internal-proxies`
  to a regex of the ingress subnet only (values-azure-*.yaml, from the Terraform subnet output), so that the
  security WARN logs record the client address instead of the ingress pod (PCI DSS 10.2.2). Never without that
  restriction: any caller could then forge `X-Forwarded-For` / `X-Forwarded-Proto`. HSTS is set by the ingress (TLS
  ends there; the app sees plain HTTP and writes no `Strict-Transport-Security`).
- Read audit of the Terraform state: diagnostic setting (StorageRead / StorageWrite / StorageDelete) on
  `blobServices/default` of the tfstate account, to a central Log Analytics workspace (checkov CKV2_AZURE_21, skipped
  until then).
- Tenant Restrictions v2 for the cluster egress to `login.microsoftonline.com`.
- Entra admin group: role-assignable group, membership through PIM (just-in-time), access reviews.
- ~~Separate vault for the migrator password~~: superseded by the next item (no migrator password left to store).
- Migrator in Entra ID too (identity dedicated to the migrations Job, same pattern), then
  `password_auth_enabled = false` on the server: removes the last application password and lets
  `PG-ADMIN-PASSWORD` leave Terraform. `pgadmin` then stays only as a break-glass account (password auth turned
  back on for an incident).
- `azurerm_federated_identity_credential.parent_id` is deprecated in azurerm 4.x (renamed
  `user_assigned_identity_id`, removed in 5.0): switch once the minimum provider version is checked.
- Provision the Azure Postgres CA bundle ConfigMap `postgres-ca` (now required by the dev and prod values).
- **Azure Firewall in the hub for prod** (PCI-DSS 1.3.2 / 1.4: outbound traffic from the cardholder data
  environment restricted to what is needed, at a controlled boundary). AKS with `outbound_type =
  userDefinedRouting` (UDR to the firewall instead of the NAT Gateway) and an application-rule allowlist limited to
  the FQDNs AKS requires plus the PSPs. This also covers node and `hostNetwork` egress and adds SNI filtering. The
  firewall's public IP then becomes the one given to the PSPs.
- Image signing (Notation for ACR-native, or cosign keyless) and verification at admission (Ratify + Azure Policy):
  roadmap phase 6.
- Cluster-side control of the chart's prod guards: `--set strict=false` (or rendering without
  `values-azure-prod.yaml`) disables them all, by design (break-glass). Enforce from the cluster instead: a
  namespace label read with `lookup`, or admission rules (Kyverno / Azure Policy) requiring the CiliumNetworkPolicy,
  default deny and digests in the prod namespace.
- Post-deploy DNS smoke test: from an app pod, an unlisted name must get `REFUSED`, the PSP and Postgres names must
  resolve.
- Orphan hook: when `networkPolicy.egress.fqdn.enabled` goes from on to off, the hook CiliumNetworkPolicy
  `payment-migrations-dns` is not rendered any more but is not deleted by Helm (hooks are not tracked): delete it by
  hand.
- First upgrade that turns FQDN egress on: the plain NetworkPolicy loses its port 53 rule while the new
  CiliumNetworkPolicy is applied, which may cause a brief DNS gap for running pods; plan it in a quiet window.
