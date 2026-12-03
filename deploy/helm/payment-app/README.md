# Helm chart `payment-app`

Deploys **the app only**: Deployment (no `replicas`, driven by the HPA), Service, HPA, PDB, ServiceAccount,
ConfigMap, NetworkPolicy and, on Azure, `SecretStore` + `ExternalSecret` (Key Vault → `payment-secrets` Secret) and
`CiliumNetworkPolicy` (outbound HTTPS to the PSP FQDNs only).

- **Secrets as files, never as environment variables**: the Secret is mounted read-only under
  `/run/secrets/payment` (mode `0440`, `fsGroup` 10001) and read by Spring
  (`SPRING_CONFIG_IMPORT=optional:configtree:/run/secrets/payment/`, file name = property name).
  `secrets.files` renames the keys of the local Secret (`POSTGRES_USER` → `DB_USER`...); on Azure, the keys produced
  by the ExternalSecret already are the file names (`payment.crypto.keys.<keyId>`) and the app
  has no Postgres password any more (`postgres.auth: entra`, see below).
  Mode `0440`, not `0400`: the files belong to root and the app (uid 10001) reads them through the group.
- **Actuator on port 8081** (`management.port`): probes on that port, Service limited to 8080 (port 8081 optional
  via `service.metricsPort.enabled`), NetworkPolicy opening 8081 only to `networkPolicy.ingress.monitoringNamespaces`.
  Kubelet probes are not subject to NetworkPolicies.
- **Monitoring** (`monitoring.*`, all off by default, Prometheus Operator CRDs `monitoring.coreos.com/v1`):
  `PodMonitor` scraping `/actuator/prometheus` on the management port of each pod (with `networkPolicy.enabled`, the
  chart refuses to render unless `networkPolicy.ingress.monitoringNamespaces` lists the Prometheus namespace: a
  closed port would silence every alert), `PrometheusRule` from `files/payment-alerts.rules.yml` (requires the
  PodMonitor: `PaymentMetricsAbsent` matches its job label `<namespace>/payment-app`), Grafana dashboard ConfigMap
  from `files/payment-dashboard.json`, always in the release namespace (the Grafana sidecar must search it, e.g.
  kube-prometheus-stack `grafana.sidecar.dashboards.searchNamespace`), label `monitoring.grafanaDashboard.label`
  (only `grafana_dashboard`-like keys accepted; `monitoring.grafanaDashboard.namespace` was removed and is refused). `monitoring.labels` adds labels such as `release: kube-prometheus-stack` for the
  operator's selectors. Metrics are described in the root README (Observability).
- **Consumers** (`consumers`, not secret) rendered to `/etc/payment/config/consumers.yml`. Profile `azure`
  ([ADR-0009](../../../docs/adr/0009-oauth2-client-credentials.md)): each consumer is an OAuth2 client (`clientId` =
  Entra ID app registration), API keys are refused (`apiKeyFile` fails the render), and the token validation settings
  `jwt.issuer` / `jwt.audience` (client id of the API app registration, not `api://`) / `jwt.jwkSetUri` are required and
  rendered in the same file; `login.microsoftonline.com` is allowed in the egress rules for the key set. Other profiles:
  the SHA-256 of each API key stays a secret file (`apiKeyFile`). Empty = declared by the Spring profile (`local`).
  The Entra app registrations (Terraform) and deleting the old `API-KEY-SHA256-*` Key Vault secrets are a later item.
- **Verified Postgres TLS** (`postgres.tls.caConfigMap`): the `root.crt` ConfigMap is mounted under
  `/etc/postgres-ca` and the JDBC URL switches to `sslmode=verify-full&sslrootcert=...` (any existing `sslmode` /
  `sslrootcert`, such as the `?sslmode=require` of the Terraform output, is removed: verify-full wins).

## This chart replaces the app part of `deploy/k8s/k8s-local.yml`

Both define the same objects (`payment-app`, NetworkPolicy...): **do not apply both**.
Locally with the chart, Postgres comes from elsewhere:

- **docker compose**: `docker compose up -d postgres`, then `--set config.dbUrl=jdbc:postgresql://host.docker.internal:5432/payment_db`
  and `--set waitForPostgres.host=host.docker.internal`;
- **or only the Postgres section of `k8s-local.yml`** (headless Service + StatefulSet + their NetworkPolicy),
  extracted to a separate file and applied before the chart.

The `payment-secrets` Secret is created from `.env`, as the launch scripts (`scripts/launchK8s.cmd`,
`scripts/k8s-up.sh`) do:

```bash
kubectl create secret generic payment-secrets -n payment --from-env-file=.env
helm upgrade --install payment-app deploy/helm/payment-app -n payment
```

### Tested locally (2026-11-28, Docker Desktop kind, 3 nodes)

Installed in a separate namespace, `payment-helm`, next to the `payment` deployment of the launch scripts: image
`payment-gateway-lab:batch3` (distinct tag, imported into the 3 nodes), Secret from `.env`, Postgres section of
`k8s-local.yml` with `namespace: payment-helm`, then
`helm upgrade --install payment-app deploy/helm/payment-app -n payment-helm --set service.type=ClusterIP --set image.tag=batch3 --wait`
(ClusterIP: the `payment` LoadBalancer already holds port 8080) and `kubectl port-forward svc/payment-app 18080:8080`.

| Check | Result |
|---|---|
| migrate-only Job (same container as the hook, plain Secret instead of External Secrets) on an empty database | `Complete`, exit code 0, 2 migrations applied, no web server |
| 3 pods `Ready`, spread across the nodes | OK |
| Container environment variables: `DB_PASSWORD`, `DB_USER`, `CRYPTO`, `API_KEY` | none |
| `/run/secrets/payment/*` files (`-r--r----- root app`), readable by uid 10001 | OK (6 files) |
| Probes (startup, readiness, liveness) on the `management` port; `:8081/actuator/health/readiness` | 200, 0 restarts |
| `/actuator/health` on 8080 (pod and Service) | 404 |
| README walkthrough: `ECOMMERCE` authorization, replay of the same `Idempotency-Key`, capture, partial refund | `AUTHORIZED` 201 → 200 → `CAPTURED` → refund of 1000 recorded |
| Isolation: another merchant on this payment / `ECOMMERCE` key on the merchant API | 404 / 403 |
| NetworkPolicy, from a pod in the `default` namespace: app 8080 / 8081 | open / blocked |
| Restart with `SPRING_FLYWAY_ENABLED=false` (as in Job mode) | 3 pods `Ready`, no Flyway line |
| App logs: no consumer payload data, no secret | OK |

Not tested locally: the Helm hook of Job mode and External Secrets (they need Workload Identity, hence Azure), and
verify-full TLS (no CA on the local Postgres).
Cleanup: `helm uninstall payment-app -n payment-helm` then `kubectl delete namespace payment-helm`.

## On Azure

`values-azure-dev.yaml` (plus `values-azure-prod.yaml` for prod): every value comes from a Terraform output.
Prerequisites, applied by the platform group ("RBAC Cluster Admin") before the first deploy: the `payment`
namespace with the label `pod-security.kubernetes.io/enforce: restricted`, the admission policy
`kubectl apply -f deploy/k8s/policies/eso-serviceaccounts-vap.yml`, the `postgres-ca` ConfigMap (Azure CA bundle,
dev and prod), External Secrets Operator in the cluster, the Workload Identity webhook (enabled by
`workload_identity_enabled` in the AKS module), and `kubectl apply -f deploy/k8s/addons/azure-monitor-agentconfig.yml`
(no collection of environment variables by Container Insights).

Deploy with `helm upgrade --install payment-app deploy/helm/payment-app -n payment -f ...` and **without**
`--create-namespace`: the CI deployer is "RBAC Admin" on `<AKS id>/namespaces/payment` only and cannot create a
cluster-scoped Namespace (Forbidden, even when it already exists).

## Passwordless Postgres (Entra ID)

`postgres.auth: entra` (`values-azure-*.yaml`, mandatory in prod); `password` by default (local kind).

| | App (`payment-app`) | External Secrets (`payment-eso`, `payment-migrations-eso`) |
|---|---|---|
| Azure identity | `id-<env>-app`: `serviceAccount.workloadIdentity.clientId` (output `app_identity_client_id`) | `id-<env>-eso`: `secrets.externalSecrets.workloadIdentity.clientId` (output `eso_identity_client_id`) |
| Rights | Postgres role member of `payment_app` (DML), **no** Key Vault role | "Key Vault Secrets User" on the app vault |
| Pods | the app pods (label `azure.workload.identity/use: "true"`) | none: ESO requests the ServiceAccount token (`serviceAccountRef`) |

The chart rejects identical identities and an ESO ServiceAccount equal to the app's: otherwise an app pod could read
the whole Key Vault. Before this version, ESO used the app ServiceAccount.

In `entra` mode:
- the **app** JDBC URL gets
  `authenticationPluginClassName=com.azure.identity.extensions.jdbc.postgresql.AzurePostgresqlAuthenticationPlugin`
  (`com.azure:azure-identity-extensions`, version pinned in the pom): on every connection **open**, the plugin
  requests an Entra token (scope `https://ossrdbms-aad.database.windows.net/.default`) and sends it as the password.
  No `channelBinding` in this URL: the token is sent in clear inside TLS (no SCRAM, nothing to bind). The
  **migration Job** URL does not change: `payment_migrator` keeps its password (SCRAM, `channelBinding`);
- `DB_USER` = `postgres.entra.principalName` (output `app_identity_name`) in the ConfigMap: a role name, not a
  secret. No `DB_PASSWORD`: `DB_PASSWORD` / `DB_USER` are rejected in `secrets.externalSecrets.data` and in
  `secrets.files`;
- `AZURE_TOKEN_CREDENTIALS=WorkloadIdentityCredential`: `DefaultAzureCredential` only tries Workload Identity (no
  fallback to the node identity through IMDS, nor to a CLI);
- FQDN egress: `login.microsoftonline.com` (exact name) is added to the DNS and 443 rules of the app
  CiliumNetworkPolicy only, never to the Job's. It is the only name needed: Workload Identity exchanges the
  ServiceAccount token (file projected by the webhook) with `AZURE_AUTHORITY_HOST`
  (`https://login.microsoftonline.com/`); IMDS (`169.254.169.254`) only serves the node's managed identities and
  stays blocked. Not verified on a real cluster: if MSAL called another alias (`login.microsoft.com`,
  `login.windows.net`) for instance discovery, it would get `REFUSED` (check the Cilium DNS proxy logs on the
  first deployment).

**Token lifetime and connection pool.** Postgres only checks the token when the connection **opens**: an open
connection outlives its token; only new connections need a fresh one. The plugin caches the credential object
(`CachingTokenCredentialProvider`, static) and `azure-identity` keeps the token in the MSAL cache: it is reused while
it expires in more than 5 minutes (`REFRESH_OFFSET`), then a new one is requested from Entra ID on the next
connection. No background refresh: renewal happens when the pool opens a connection. The `azure` profile sets
Hikari `maxLifetime` to 30 min (Hikari's default, made explicit): each connection is replaced after at most 30 min,
which bounds how long a disabled or deleted principal keeps access through an open connection. A captured token
stays replayable until its `exp`, whatever `maxLifetime` is: a Workload Identity token can last up to about 24 h,
to be measured (`exp - iat`) on the first deployment. **Entra ID outage = database outage for the app**: open
connections keep working until they are recycled, new ones fail.

Verified outside Azure by `AzureEntraAuthenticationTest` (Testcontainers): a local Postgres with cleartext password
auth (as Azure does for Entra tokens), a role whose password is a fake token, and a test `TokenCredential` plugged
in through the plugin property `azure.tokenCredentialProviderClassName` (an interface from an `implementation`
package, i.e. internal to the library): the plugin does send the token as the password, with the Azure Postgres
scope, another token is rejected, and the `azure` profile starts without any `DB_PASSWORD`.
`AzureIdentityHttpStackTest` checks that the `azure-identity` HTTP stack is the JDK `java.net.http` client
(`azure-core-http-jdk-httpclient`, the only `HttpClientProvider` on the classpath; Netty is excluded) and that it works. Postgres role: `deploy/terraform/sql/002-app-entra-principal.sql`.

## Flyway migrations

Two mutually exclusive modes (the chart rejects both at once):

- `secrets.flywayUser.enabled`: Flyway runs in the app pod as `payment_migrator`. Simple, but the DDL credentials
  are in every pod.
- `migrations.job.enabled` (on in `values-azure-*.yaml`): Helm hook Job (`pre-install,pre-upgrade`) with its own
  ServiceAccount (no Workload Identity) and its own `payment-migrator-secrets` Secret; the migrations ServiceAccount,
  SecretStore, ExternalSecret and NetworkPolicy are hooks too, created before the Job; the app starts with
  `SPRING_FLYWAY_ENABLED=false` and never sees those credentials. The Job runs the image in **migrate-only** mode
  (`PAYMENT_MIGRATE_ONLY=true`, class `MigrateOnlyApplication`): minimal DataSource + Flyway context, no web server,
  keys or consumers, exit code 0 / 1. Verified by `MigrateOnlyApplicationTest` (Testcontainers) and on kind (table
  above).

How Job mode works: the Job **and everything it depends on** (ServiceAccount without Workload Identity, dedicated
External Secrets ServiceAccount + `SecretStore`, the migrator `ExternalSecret`, NetworkPolicy) are
`pre-install,pre-upgrade` hooks: they are created before the release resources, both on the first install and when
moving from mode 1 to mode 2. The Job reads `config.dbUrl` and the profile from the values of the current release
(not from the app ConfigMap, which in pre-upgrade is still the previous release's).

Known limits of Job mode:
- **`--timeout`**: Helm waits for the Job; make it longer than `migrations.job.activeDeadlineSeconds` (900 s by
  default, External Secrets sync included), e.g. `--timeout 20m`.
- **Cleanup**: the migrations ExternalSecret (and its Secret), SecretStore and External Secrets ServiceAccount are
  deleted after a successful run (`hook-succeeded`, to be confirmed on a real cluster). **After a failure** they
  stay (`helm uninstall` ignores hooks): delete the objects labelled `app.kubernetes.io/component=migrations` by
  hand.
- Terraform creates the `payment-migrations-eso` federated identity needed by the migrations `SecretStore`.

## Secret rotation and revocation

The pod reads its secret files at startup. The `checksum/secrets` annotation restarts the pods when the secret
**mapping** changes in the values (`secrets.files`, `externalSecrets.data`, Key Vault names).
A new **value** in Key Vault (rotation, API key revocation) does not change the values: External Secrets updates the
Secret at its next `refreshInterval` (1 h), but the app keeps the old value in memory. Procedure:

1. change the value in Key Vault;
2. force the sync: `kubectl annotate externalsecret payment-secrets -n payment force-sync=$(date +%s) --overwrite`;
3. restart: `kubectl rollout restart deployment/payment-app -n payment` (PDB: at least 2 pods keep serving).

Can be automated with [Reloader](https://github.com/stakater/Reloader) (annotation on the Deployment).

## Changing profile requires a fresh database

The `local` profile also applies the `db/seed` repeatable migration (demo PSP contracts). A database migrated with
`local` and then started with `azure` fails Flyway validation (applied migration not found). Moving from `local` to
`azure` requires a **fresh database**; `ignore-migration-patterns` is deliberately not added.

## Render guards

- **`strict: true`** (`values-azure-prod.yaml`): a single prod flag that turns on every guard below (digest,
  profile, placeholders, verified TLS, default deny, FQDN egress, `postgres.auth: entra`) whatever the other values,
  and requires `image.requireDigest: true`: `--set image.requireDigest=false` no longer disables the prod guards, it
  is rejected.
- `image.requireDigest: true` (or `strict`): rejected without an `image.digest` of the form `sha256:<64 hex>`.
  Rendering the prod values therefore needs `--set image.digest=sha256:...`.
- `config.allowLocalProfile: false` (or `strict`): a Spring profile containing `local` is rejected.
- `postgres.tls.required: true` (or `strict`): rejected without `postgres.tls.caConfigMap` (verified TLS is
  mandatory); rendering the prod values therefore also needs `--set postgres.tls.caConfigMap=<ConfigMap>`. The URL
  adds `channelBinding=require` (`postgres.tls.channelBinding`, pgjdbc 42.7.4).
- `strict` or `image.requireDigest`: any value left as `<...>` (Terraform output not copied) is rejected.
  `strict`: `networkPolicy.enabled` + `networkPolicy.defaultDeny` are mandatory.
- **Break glass**: `--set strict=false`, or a render without `values-azure-prod.yaml`, turns off every prod guard at
  once. That is intended (an operator decision during an incident); nothing in the chart can prevent it. A
  cluster-side control (namespace label read with `lookup`, or Kyverno / Azure Policy admission) is in the backlog
  (ADR-0006).
- `management.port`: a port number that differs from the API ports (container 8080 and `service.port`): the
  actuator endpoints health / info / prometheus / metrics are open without authentication on that port only. The app
  refuses the same mistake at startup.
- `secrets.flywayUser.enabled` requires `secrets.externalSecrets.enabled`; mutually exclusive with
  `migrations.job.enabled`.
- `postgres.auth`: `password` or `entra`. `entra` requires `serviceAccount.workloadIdentity.enabled` + `clientId`,
  `postgres.entra.principalName` and `postgres.tls.caConfigMap` (dev included: the Entra token is a cleartext
  password inside TLS, and `sslmode=require` without certificate verification would let it be captured and
  replayed), and rejects `DB_PASSWORD` / `DB_USER` in `secrets.externalSecrets.data` or `secrets.files`.
  `secrets.externalSecrets.enabled` requires `secrets.externalSecrets.workloadIdentity.clientId`, different from the
  app's, and a `serviceAccountName` that is neither the app's nor the migrations'.
- `consumers[].apiKeyFile` must look like `API_KEY_SHA256_<NAME>` (a file name, never a value) and is refused with
  profile `azure`, where `consumers[].clientId` and `jwt.*` are required.
- `networkPolicy.egress.fqdn`: `fqdns` and `extraDnsNames` only accept exact lower-case names (no wildcard);
  `patterns` only accepts `*.<domain>.<tld>` (`*`, `*.com`, `api.*.com`, `**.x.com` rejected); `clusterDnsNames`
  only names under `.cluster.local` or `*.<ns>.svc.cluster.local`. In every environment: no name or pattern
  (`fqdns`, `patterns`, `extraDnsNames`) under a **shared domain** (`core.windows.net`, `database.windows.net`,
  `azure-api.net`, `cloudfront.net`, `fastly.net`, `amazonaws.com`, `github.io`, `herokuapp.com`, `co.uk`...
  45 suffixes, list `payment-app.sharedSuffixes`).
  With `strict` (prod): `fqdn.enabled` mandatory, at least one name in `fqdns`, `patterns` only with
  `allowPatterns: true`, punycode labels (`xn--`) only with `allowPunycode: true`, and no reserved name (`.example`,
  `.test`, `.invalid`, `.localhost`, `.local`, `.internal`, `.lan`, `.home.arpa`, `example.com` / `.net` / `.org`):
  rendering the prod values therefore also needs `--set networkPolicy.egress.fqdn.fqdns[0]=<PSP API host>`.
- `.github/workflows/helm.yml` matches on substrings of the guard messages: change both together.

## Security notes

- **Namespace**: neither the chart nor the CI deployer creates it (no `--create-namespace` on Azure); the platform
  group creates it before the first deploy. It must carry the Pod Security Admission label
  `pod-security.kubernetes.io/enforce: restricted` (the Deployment complies: non-root, seccomp, no capabilities,
  read-only rootfs).
- **Images**: in prod, deploy by `image.digest`. Backlog: image signing (Notation) and admission-time verification
  (Ratify + Azure Policy).
- **NetworkPolicy**: ingress 8080 from the ingress controller, egress DNS, Postgres and HTTPS. Outbound HTTPS depends
  on `networkPolicy.egress.fqdn.enabled`:
  - `false` (default, local kind without Cilium CRDs): HTTPS to the Internet (`0.0.0.0/0` minus private ranges and
    IMDS);
  - `true` (`values-azure-dev.yaml`, `values-azure-prod.yaml`): the Internet rule is **not** rendered and a
    `CiliumNetworkPolicy` (`payment-app-egress-fqdn`) only allows 443/TCP to `fqdns` (`matchName`) and `patterns`
    (`matchPattern`). Kubernetes and Cilium policies are additive (union of allows): keeping the Internet rule would
    make name filtering useless. The same policy routes DNS to CoreDNS through the Cilium DNS proxy, which maps the
    allowed names to the resolved IPs. Needs Cilium with FQDN filtering: on AKS, ACNS security (Terraform
    `aks_fqdn_filtering_enabled`, paid).
  - **Restricted DNS**: `rules.dns` only resolves `fqdns`, `patterns`, `fqdn.extraDnsNames` (app only), the Postgres
    host taken from `config.dbUrl` (ignored while it is a `<...>` placeholder or an IP: in dev, copy the `db_url`
    output) and `fqdn.clusterDnsNames` (empty on Azure: the app resolves no cluster name, and an ExternalName
    Service would make CoreDNS forward any name); every other name gets `REFUSED` (no DNS exfiltration to an
    arbitrary domain). The list is never empty: with no name at all, an impossible `.invalid` name is rendered (an
    empty list could read as "all DNS"). The `config.dbUrl` host is checked when filtering is on: IP, short name, or
    lower-case DNS name without a trailing dot, after an optional `user:password@`; a multi-host URL (`h1,h2`) is
    **rejected** (DNS would only allow the first host). So that this list is the only DNS rule, the NetworkPolicy
    **no longer** allows port 53 in this mode (an L4 allow on port 53 would permit every query). The migration Job
    has its own `CiliumNetworkPolicy` (`payment-migrations-dns`, hook): DNS limited to Postgres and the cluster, no
    HTTPS (`extraDnsNames` does not apply). Pods use `dnsConfig.options ndots: "1"`, and that is **mandatory**: the
    proxy answers `REFUSED` for names not allowed and glibc stops walking the search list on `REFUSED`. With
    `ndots: 5` (default), `psql-x.postgres.database.azure.com` would first be queried as
    `psql-x...azure.com.payment.svc.cluster.local`, refused, and never resolved. Only allowed FQDNs work, plus short
    names of a namespace whose `*.<ns>.svc.cluster.local` is in `clusterDnsNames`.
  - **Source of the list**: the hosts called by the PSP connectors (`src/main/java/.../adapter/out/psp`). The only
    current PSP, `SANDBOX`, is simulated in-process (`SimulatedSandboxPspApi`): the app calls no external host, so
    the dev list is empty (no outbound HTTPS allowed) and the prod list has to be filled in (the render fails while
    it is empty). Each new HTTP connector adds the host name of its API URL.
  - **Shared hosting**: a PSP served from a shared domain (`*.azurewebsites.net`, an `*.s3.amazonaws.com` bucket, a
    `*.cloudfront.net` distribution...) is rejected, even as an exact name: its front-end IPs also serve other
    customers' sites. Ask the PSP for its own domain (`api.<psp>.com`). The shared-domain list is not exhaustive (no
    Public Suffix List in Helm).
  - **Limits**: DNS-based filtering (a learned IP stays allowed for the TTL); a PSP behind a CDN shares its IPs with
    other sites, which become reachable by IP during that TTL (no SNI check); filtering only applies to **pods**:
    nodes, `hostNetwork` pods and privileged pods go out unfiltered through the NAT Gateway, with the IP the PSPs
    allowlist. The only protection today is the namespace PSA `restricted` label (manual prerequisite, above). In
    prod the target is Azure Firewall in the hub (PCI-DSS 1.3.2 / 1.4, see ADR-0006).
