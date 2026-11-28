# Terraform – Azure infrastructure for payment-gateway-lab

Only the app runs in Kubernetes (AKS, stateless). Everything with state is a managed service outside the cluster.

```
                 PSP A / PSP B  ◄── fixed outbound IP (PSP allowlist)
                        ▲
                  NAT Gateway
                        │
┌──────────────── vnet-payment-dev-frc (10.20.0.0/16) ─────────────────────┐
│ snet-aks /22      AKS: system pool (add-ons) + apps pool (payment-app)   │
│                   CNI Overlay + Cilium, Workload Identity, Entra RBAC    │
│     ESO: Entra token of id-payment-dev-frc-eso ──► Key Vault (PE)        │
│     app: Entra token of id-payment-dev-frc-app (no Key Vault role)       │
│                        │ (login.microsoftonline.com, 443)                │
│ snet-postgres /24 ◄────┘ PostgreSQL Flexible 16: Entra auth (app),       │
│                          password (migrator, pgadmin)                    │
│ snet-pe /24       Private Endpoints: Key Vault, ACR (Premium)            │
└──────────────────────────────────────────────────────────────────────────┘
  ACR (AcrPull for the kubelet)      Log Analytics (Container Insights)
```

## Layout

| Directory | Purpose |
|---|---|
| `bootstrap/` | State storage account (local state, once per subscription) |
| `modules/network` | VNet, subnets (`for_each`, delegation), NAT Gateway, private DNS zones |
| `modules/aks` | Cluster, control-plane identity, `apps` pool |
| `modules/acr` | Registry, `AcrPull`, optional Private Endpoint |
| `modules/keyvault` | RBAC vault, roles, Private Endpoint |
| `modules/postgres` | Private Flexible Server, `payment_db` database, Entra admins |
| `stacks/payment` | Wires the modules for one environment (written once) |
| `envs/dev/`, `envs/prod/` | Environment values, backend (one state per env), provider |
| `*/tests/*.tftest.hcl` | Offline `terraform test` suites (`mock_provider`, no Azure) |

## Running it

Prerequisites: Terraform >= 1.11, Azure CLI, `az login`, then `$env:ARM_SUBSCRIPTION_ID = "<id>"`
(`export ARM_SUBSCRIPTION_ID=<id>` in bash).

```powershell
terraform -chdir=bootstrap init
terraform -chdir=bootstrap apply
terraform -chdir=bootstrap output backend_config   # copy into envs/<env>/backend.hcl (tfstate-dev / tfstate-prod)

cd envs/dev
terraform init -backend-config=backend.hcl
terraform plan -var="key_vault_secrets_officer_principal_id=<object id>" `
  -var='aks_api_server_authorized_ip_ranges=["<your ip>/32"]' -out=dev.tfplan
terraform apply dev.tfplan
```

Without a subscription, nothing is created:

```powershell
terraform -chdir=stacks/payment init
terraform -chdir=stacks/payment test     # same in modules/acr, modules/aks, modules/network, modules/postgres
terraform -chdir=envs/prod init -backend=false
terraform -chdir=envs/prod test          # the prod values pass every validation
```

CI ([.github/workflows/terraform.yml](../../.github/workflows/terraform.yml)):

- **PR**: fmt, validate, tests, tflint, checkov ([.checkov.yaml](.checkov.yaml), justified exceptions), then a
  **dev-only** plan with the dev-pr identity (`-lock=false -refresh=false`: without access to the secrets the plan
  does not see drift made outside Terraform; it shows in the main plan). The PR comment is posted by a separate job
  that does not run Terraform (the only job with `pull-requests: write`).
- **main**: `plan-dev` → `apply-dev`, then `plan-prod` → `apply-prod`. Each plan is saved, published in the run
  summary, and **that exact plan** is applied: the `prod` environment reviewer approves knowing the plan. Prod jobs
  run on self-hosted runners inside the VNet (`vars.PROD_RUNNER_LABEL`).
- **Prod runners**: **ephemeral (JIT)**, destroyed after one job, in a **runner group** restricted to this repo and
  to the `.github/workflows/terraform.yml@refs/heads/main` workflow. Every prod job starts with a guard (push to main
  only) and ends with a cleanup (`tfplan`, `.terraform`, `~/.azure`). **On a personal repository** (no runner
  groups), prod jobs must **not** use self-hosted runners: a PR workflow could target one and reuse what it left
  behind.

## CI identities

OIDC, one federated identity per use.

| Identity | OIDC subject | Azure roles |
|---|---|---|
| **dev-pr** | `pull_request` | Reader on the dev RG, Storage Blob Data Reader on `tfstate-dev`. **No** Key Vault or AKS role (PR code reads no secret) |
| **dev-plan** | `environment:dev-plan` (main) | Reader on the dev RG, Azure Kubernetes Service Cluster User Role on dev AKS, Key Vault Secrets User on both dev vaults, Storage Blob Data Reader on `tfstate-dev` |
| **prod-plan** | `environment:prod-plan` | The same, on the prod resources and `tfstate-prod` |
| **dev apply** | `environment:dev` | Contributor on the dev RG; Role Based Access Control Administrator with an **ABAC condition** limited to the AcrPull, Key Vault Secrets User, Key Vault Secrets Officer, Network Contributor, Azure Kubernetes Service Cluster User Role, Azure Kubernetes Service RBAC Admin and Azure Kubernetes Service RBAC Cluster Admin roles (and, for the last three, to the `aks_cluster_admin_group_object_id` / `aks_namespace_deployer_principal_id` principals only); Storage Blob Data Contributor on `tfstate-dev` |
| **prod apply** | `environment:prod` (required reviewers) | The same, on prod and `tfstate-prod` |

**Accepted residual risk**: refreshing a Terraform-managed secret requires reading it. The dev-plan and prod-plan
identities therefore read `PG-ADMIN-PASSWORD`, and prod-plan runs on every push to `main`, **before** the prod
approval: code merged to `main` can read it. Mitigations: reviewers on `prod-plan` too, or take that secret out of
Terraform (Entra-only auth on Postgres).

- The apply identity is also `key_vault_secrets_officer_principal_id` (a single GitHub variable per environment,
  `DEV_KV_OFFICER_PRINCIPAL_ID` / `PROD_KV_OFFICER_PRINCIPAL_ID`): it writes `PG-ADMIN-PASSWORD` to the
  `kv-<env>-adm` admin vault, on which neither ESO nor the app has **any** role.
- `postgres_entra_admin_group` (GitHub variables `DEV_PG_ENTRA_ADMIN_GROUP` / `PROD_PG_ENTRA_ADMIN_GROUP`, JSON
  `{"display_name": "...", "object_id": "..."}`, not a secret): the Postgres Entra admin group.
- Kubernetes API access (Azure RBAC for Kubernetes, no local account): **two principals only**.
  `aks_cluster_admin_group_object_id` (variables `DEV_AKS_ADMIN_GROUP_OBJECT_ID` / `PROD_AKS_ADMIN_GROUP_OBJECT_ID`):
  platform group, "RBAC Cluster Admin"; before the first deploy it creates the `payment` namespace (PSA label
  `pod-security.kubernetes.io/enforce: restricted`), applies
  [deploy/k8s/policies](../k8s/policies/eso-serviceaccounts-vap.yml) and installs ESO. `aks_namespace_deployer_principal_id` (`DEV_AKS_DEPLOYER_PRINCIPAL_ID` /
  `PROD_AKS_DEPLOYER_PRINCIPAL_ID`): CI identity that runs `helm upgrade`, "RBAC Admin" on the `payment` namespace
  **only** (scope `<AKS id>/namespaces/payment`), no right on cluster-scoped objects. The two must differ
  (validation). Without the ABAC condition on the principals, the apply identity could grant itself "RBAC Cluster
  Admin": configure it together with the identity.
- The stack creates its resource group: with "Contributor on the RG", the RG must be created beforehand (platform
  team) and imported (`import {}`); otherwise use Contributor on a subscription dedicated to the environment.
- Rights on the state containers are declared in the bootstrap (`state_writers`, `state_readers`).
- No prod identity can be used from a PR.

## GitHub environments

Create them in Settings > Environments, or as code with [deploy/github](../github/main.tf) (`integrations/github`
provider, validated offline, never applied):

| Environment | Deployment branch | Reviewers | Identity (variables `AZURE_CLIENT_ID`, `AZURE_SUBSCRIPTION_ID`) |
|---|---|---|---|
| `dev-plan` | `main` only | no | dev-plan |
| `dev` | `main` only | no | dev apply |
| `prod-plan` | `main` only | no | prod-plan |
| `prod` | `main` only | **yes**, no self-approval | prod apply |

No GitHub secret, at repository or environment level: everything is OIDC. These protections only count if they are
actually configured; workflow comments protect nothing.

## Postgres roles (once per environment, outside Terraform)

Terraform creates the server's local admin (`pgadmin`, password stored as `PG-ADMIN-PASSWORD` in the **admin**
vault `kv-<env>-adm`, separate from the vault ESO reads) and the **Entra admin**: the `postgres_entra_admin_group`
group (DBA / platform team). The app and Flyway use two least-privilege roles
([sql/001-app-roles.sql](sql/001-app-roles.sql)), and the app connects **without a password**
([sql/002-app-entra-principal.sql](sql/002-app-entra-principal.sql)):

1. From the VNet (self-hosted runner: `runner_cidrs` also opens 5432 to `snet-postgres`; in dev,
   `az aks command invoke`), logged in **as the Entra admin group** with your own token
   (`az account get-access-token --resource-type oss-rdbms`, in `PGPASSWORD` for the session):
   `psql "host=<fqdn> dbname=payment_db user=<group> sslmode=verify-full sslrootcert=<CA bundle>" -v passwordless=1 -f sql/001-app-roles.sql`
   (verified TLS: the token is sent as the password; Azure CA bundle, the one in the `postgres-ca` ConfigMap).
   Only the `payment_migrator` password is asked for (`\prompt`, never on the command line); `payment_app` is
   created `NOLOGIN`. The group must **own** `payment_db` (or be a member of the owning role): otherwise the
   `REVOKE` on the database is only a WARNING, and 001 stops with an error. The same group runs 001 and 002: on
   PostgreSQL 16, granting a role requires the ADMIN option, which only its creator gets.
2. Store in Key Vault: `DB-MIGRATOR-USER` = `payment_migrator`, `DB-MIGRATOR-PASSWORD` (`az keyvault secret set`).
   **No more `DB-USER` / `DB-PASSWORD`** (delete those of an existing environment after step 3). Other app secrets:
   one `PAYMENT-CRYPTO-KEY-<keyId>` entry per AES key (e.g. `PAYMENT-CRYPTO-KEY-dev-2026-11`, file
   `payment.crypto.keys.dev-2026-11` in the pod) and `API-KEY-SHA256-<CONSUMER>`.
3. Right after the apply, on the `postgres` database (same `sslmode=verify-full`):
   `psql ... dbname=postgres ... -v principal_name=<output app_identity_name> -v principal_oid=<output app_identity_principal_id> -f sql/002-app-entra-principal.sql`
   (`pgaadauth_create_principal_with_oid`: role bound to the identity's object id, skipped if it already exists;
   `GRANT payment_app TO ...`). Re-runnable.
4. Then `helm upgrade` (`postgres.auth: entra`): DB_USER = `app_identity_name`, Entra token as the password; the
   ExternalSecret only reads `payment_migrator` (Flyway Job) and the app secrets.
5. Environment moving from password to Entra ID only (001 run without `passwordless`): **once the rollout is done**,
   re-run 002 with `-v disable_app_password=1` (`payment_app` becomes `NOLOGIN` without a password), then delete
   `DB-USER` / `DB-PASSWORD` from Key Vault. Before the rollout, pods still in password mode would lose the
   database.

The Flyway history is revoked from `payment_app` by the app's `afterMigrate` callback
(`src/main/resources/db/callback/afterMigrate.sql`, run by the migrator, the table owner, on every migration,
migrate-only Job included): the order of 001 versus the first deployment no longer matters; the blocks in 001 and
002 remain as a safety net.

**Entra admins and nested groups**: the "a workload identity is not an admin" postconditions compare the object ids
passed to Terraform; they cannot see an identity that is a **member** of the admin group (directly or through a
nested group). Backlog: role-assignable group (only privileged role admins manage its members), PIM membership
(just-in-time) and access reviews.

Role design: the Entra principal is a **member** of `payment_app` (`WITH INHERIT TRUE, SET FALSE`) instead of
getting copied rights. `payment_app` stays the single definition of the DML rights: the default privileges of 001
(`ALTER DEFAULT PRIVILEGES FOR ROLE payment_migrator ... TO payment_app`) apply to the tables Flyway creates later,
and the Flyway history stays out of reach (verified on a local Postgres 16 with a simulated `pgaadauth`).

`db_passwordless = false` (not used by the envs): no app identity, back to `DB-USER` / `DB-PASSWORD`.

## Design choices and caveats

- **Secrets and state.** The Postgres admin password is an `ephemeral` resource passed to write-only attributes
  (`administrator_password_wo`, `value_wo`): it is neither in the state nor in the plan. Rotation: increment
  `postgres_password_version`. The AES key and the API key hashes are put in Key Vault outside Terraform. Log
  Analytics has no shared key (`local_authentication_enabled = false`). What remains: the state holds the other
  resource attributes (ids, FQDNs...), and the CI `tfplan` artifact embeds a copy of the prior state (run-private
  artifact, 1-day retention, deleted from the runner at the end of the job).
- **Secrets in the cluster.** External Secrets Operator reads Key Vault with **its own** identity (`id-<env>-eso`,
  "Key Vault Secrets User", federated with the `payment-eso` and `payment-migrations-eso` ServiceAccounts, which no
  pod runs as) and creates the `payment-secrets` Secret (same name as on kind). "No pod runs as them" is enforced
  at admission by [eso-serviceaccounts-vap.yml](../k8s/policies/eso-serviceaccounts-vap.yml)
  (ValidatingAdmissionPolicy, applied by the platform group): pods, TokenRequests (except from the ESO controller)
  and long-lived token Secrets are rejected for these ServiceAccounts in `payment`. Creating an ExternalSecret is
  still a vault read: only the CI deployer can do it (namespace RBAC).
- **Passwordless Postgres for the app** (`db_passwordless`, default `true`). Dedicated identity `id-<env>-app`
  (name = Postgres role = the chart's DB_USER), federated with `system:serviceaccount:payment:payment-app` and the
  AKS OIDC issuer, **with no Key Vault role**: a compromised app pod gets a Postgres token (`payment_app` DML
  rights), not the vault secrets. Both identities are rejected as Entra admin (postconditions), and
  `db_passwordless` requires at least one Entra admin (validation). Outputs: `app_identity_client_id`,
  `app_identity_name`, `app_identity_principal_id`, `eso_identity_client_id` (no secret;
  `workload_identity_client_id` no longer exists).
- **Leftover: password auth stays on** for the server (`password_auth_enabled = true`): the migrator
  (`payment_migrator`, Flyway Job, `DB-MIGRATOR-PASSWORD`) and `pgadmin` (bootstrap, fallback if Entra ID is down)
  still need it. Backlog: migrator on Entra ID (identity dedicated to the Job), then `password_auth_enabled = false`,
  which would also take `PG-ADMIN-PASSWORD` out of the state and CI.
- **Egress through a NAT Gateway** (`outbound_type = userAssignedNATGateway`): fixed IP for the PSPs, no SNAT
  exhaustion.
- **FQDN-filtered egress** (`aks_fqdn_filtering_enabled`, on in dev and prod): Advanced Container Networking
  Services, security part (`network_profile.advanced_networking.security_enabled`, azurerm 4.81 from the lock file).
  It enables the chart's `toFQDNs` CiliumNetworkPolicies: outbound HTTPS to the PSP names only instead of the whole
  Internet. Needs the Cilium dataplane (enforced by the AKS API; the module `precondition` is only a tripwire for a
  future refactor and cannot fail today). azurerm `~> 4.45` (first version with `advanced_networking`). **Paid**:
  ACNS is billed per node and per hour on top of the cluster (see AKS pricing); ACNS observability (Hubble) is not
  enabled. Without ACNS, AKS does not support FQDN rules (exact behaviour not verified, no cluster): turning it off
  to save money also means `networkPolicy.egress.fqdn.enabled: false` in the chart, which reopens 443 to the
  Internet.
- **Node egress is not filtered.** CiliumNetworkPolicies only apply to pods: nodes, `hostNetwork` and privileged
  pods go out freely through the NAT Gateway, whose IP is the one the PSPs allow. Current mitigation: namespace with
  PSA `restricted` (manual prerequisite). Prod target (PCI-DSS 1.3.2 / 1.4): Azure Firewall in the hub,
  `outbound_type = userDefinedRouting` (UDR to the firewall instead of the NAT Gateway), with an allowlist limited
  to the FQDNs AKS requires and those of the PSPs. Not done (cost, no hub in the lab).
- **Implicit dependencies.** The network module's `subnet_ids` and `private_dns_zone_ids` outputs carry a
  `depends_on`: AKS is only created after the NAT association, Postgres only after the DNS link.
- **Safeguards**: `prevent_destroy` on the database and the state, `ignore_changes` on the Postgres zone (HA
  failover) and the node count (autoscaler), purge protection on Key Vault.
- **Key Vault access from CI.** Dev: public access with `default_action = "Allow"`, guarded by Entra ID + RBAC
  (GitHub-hosted runners have changing IPs, an IP filter would block them). Prod: public access off, `Deny`,
  self-hosted runners going through the Private Endpoint. A 90 s `time_sleep` after the role assignments: RBAC
  propagation on the data plane is not immediate.
- **Audit logs** to Log Analytics: Key Vault (AuditEvent), AKS (kube-audit-admin, guard), Postgres (PostgreSQLLogs,
  with log_connections / log_disconnections), ACR (logins, push / pull). Prod: 365 days of total retention
  (AzureDiagnostics table), 90 of them queryable.
- **Secrets and Container Insights.** By default the agent collects the containers' environment variables: turned
  off by `deploy/k8s/addons/azure-monitor-agentconfig.yml` and `AZMON_COLLECT_ENV=false` in the chart. The chart
  also mounts the secrets as files read by Spring `configtree:`, so none is an environment variable on AKS.
- **Network filtering**: NSG on `snet-postgres` (5432 from `snet-aks` only) and `snet-pe` (443 from `snet-aks` and
  the runners), explicit deny after that; the chart's NetworkPolicy for ingress and egress.
- **Tests without Azure.** `mock_provider` simulates azurerm: naming, addressing and cross-validations are tested
  (no HA on burstable, ACR Private Endpoint only on Premium). The prod test evaluates the real AKS module
  (`override_resource`) and checks the `posture` output (SKU, private cluster, FQDN filtering, HA, retention,
  Postgres auth, Key Vault roles). The stack test checks the separate identities (federated subjects, no Key Vault
  role for the app) and rejects a workload identity as Entra admin.
- **Terraform versus Helm.** Terraform lays the platform (changes rarely), Helm / GitOps deploys the app (every
  release). The `envs/<env>` outputs (ACR, JDBC URL, Key Vault URI, client ids) feed the chart values in
  [deploy/helm/payment-app](../helm/payment-app/values-azure-dev.yaml).
- **Refactor without `moved`.** dev was never applied: moving to `stacks/payment` needs no `moved` blocks, nor does
  the identity split (`azurerm_user_assigned_identity.payment_app` becomes the app identity, `.eso` the External
  Secrets one; a rename recreates the identity anyway). If a state existed from before this refactor, it would need
  `moved { from = azurerm_x.y, to = module.payment.azurerm_x.y }`.
- **Ingress**: AKS application routing add-on (`web_app_routing`, managed NGINX in `app-routing-system`),
  referenced by the chart NetworkPolicy.

## Further work (out of the lab, for cost reasons)

Front Door or Application Gateway with WAF for ingress, Azure Firewall and a hub (landing-zone hub & spoke
topology), Managed Prometheus and Grafana, Azure Policy (deny public IPs, mandatory tags), Defender for Containers,
image signing (Notation + Ratify).
