{{/* Standard app.kubernetes.io/* labels. */}}
{{- define "payment-app.labels" -}}
{{ include "payment-app.labelsBase" . }}
app.kubernetes.io/component: api
{{- end }}

{{/* Common labels without "component": the migration objects carry component=migrations. */}}
{{- define "payment-app.labelsBase" -}}
app.kubernetes.io/name: payment-app
app.kubernetes.io/instance: {{ .Release.Name }}
app.kubernetes.io/part-of: payment-gateway-lab
app.kubernetes.io/version: {{ .Chart.AppVersion | quote }}
app.kubernetes.io/managed-by: {{ .Release.Service }}
helm.sh/chart: {{ printf "%s-%s" .Chart.Name .Chart.Version }}
{{- end }}

{{/* Selector: stable labels only (a Deployment selector is immutable). */}}
{{- define "payment-app.selectorLabels" -}}
app.kubernetes.io/name: payment-app
app.kubernetes.io/instance: {{ .Release.Name }}
{{- end }}

{{/* Image: digest (immutable) when set, otherwise tag. */}}
{{- define "payment-app.image" -}}
{{- if .Values.image.digest -}}
"{{ .Values.image.repository }}@{{ .Values.image.digest }}"
{{- else -}}
"{{ .Values.image.repository }}:{{ .Values.image.tag }}"
{{- end -}}
{{- end }}

{{/*
Guards: the chart refuses to render rather than deploy an unsafe configuration.
strict: true (values-azure-prod.yaml) turns on EVERY prod guard: digest, no local profile, no placeholder, verified
TLS, default deny, FQDN egress, Entra ID auth to Postgres (postgres.auth=entra). It requires image.requireDigest,
so turning that one off cannot weaken prod. Outside strict, image.requireDigest, postgres.tls.required and
config.allowLocalProfile keep their own effect (an environment can turn one on without being prod).
*/}}
{{- define "payment-app.guards" -}}
{{- $strict := .Values.strict }}
{{- if and $strict (not .Values.image.requireDigest) }}
{{- fail "strict (prod) requires image.requireDigest: true (deploy by immutable digest)" }}
{{- end }}
{{- if and (or $strict .Values.image.requireDigest) (not (regexMatch "^sha256:[a-f0-9]{64}$" (.Values.image.digest | default ""))) }}
{{- fail "image.requireDigest: image.digest must be sha256:<64 hex chars> (e.g. --set image.digest=sha256:...)" }}
{{- end }}
{{- if and (or $strict (not .Values.config.allowLocalProfile)) (has "local" (splitList "," (.Values.config.springProfilesActive | default "" | nospace))) }}
{{- fail "config.springProfilesActive contains \"local\" (demo seed, dev CORS) while config.allowLocalProfile is false or strict is true" }}
{{- end }}
{{- if and .Values.migrations.job.enabled .Values.secrets.flywayUser.enabled }}
{{- fail "migrations.job.enabled and secrets.flywayUser.enabled are mutually exclusive: in Job mode the migrator credentials do not belong in the app pod" }}
{{- end }}
{{- if and .Values.secrets.flywayUser.enabled (not .Values.secrets.externalSecrets.enabled) }}
{{- fail "secrets.flywayUser.enabled requires secrets.externalSecrets.enabled (the spring.flyway.user / spring.flyway.password files come from the ExternalSecret)" }}
{{- end }}
{{- if and (or $strict .Values.postgres.tls.required) (not .Values.postgres.tls.caConfigMap) }}
{{- fail "postgres.tls.required: postgres.tls.caConfigMap is required (verified TLS, sslmode=verify-full), e.g. --set postgres.tls.caConfigMap=postgres-ca" }}
{{- end }}
{{- if and (or $strict .Values.image.requireDigest) (regexMatch "<[a-z_]+>" (toYaml .Values)) }}
{{- fail (printf "unset values (%s): replace each <...> with the matching Terraform output" (regexFindAll "<[a-z_]+>" (toYaml .Values) -1 | uniq | join ", ")) }}
{{- end }}
{{- if and $strict (not (and .Values.networkPolicy.enabled .Values.networkPolicy.defaultDeny)) }}
{{- fail "strict (prod): networkPolicy.enabled and networkPolicy.defaultDeny are required (default deny in the namespace)" }}
{{- end }}
{{- include "payment-app.guardsManagementPort" . }}
{{- include "payment-app.guardsEgressFqdn" . }}
{{- include "payment-app.guardsPostgresAuth" . }}
{{- include "payment-app.guardsMonitoring" . }}
{{- if and .Values.migrations.job.enabled (not .Values.secrets.externalSecrets.enabled) }}
{{- fail "migrations.job.enabled requires secrets.externalSecrets.enabled (payment-migrator-secrets Secret from Key Vault)" }}
{{- end }}
{{- end }}

{{/*
Guard for management.port: the actuator (health, info, prometheus, metrics open without authentication, see the app's
ApiSecurityConfiguration) must never share the API port. The container API port is 8080 (deployment.yaml, port
"http") and the Service publishes service.port: the management port must differ from both. The app refuses the same
mistake at startup (management.server.port not different from server.port); this catches it at render time.
*/}}
{{- define "payment-app.guardsManagementPort" -}}
{{- $mgmt := .Values.management.port | toString }}
{{- if not (regexMatch "^[1-9][0-9]{0,4}$" $mgmt) }}
{{- fail (printf "management.port: %q rejected (expected a port number 1-65535)" $mgmt) }}
{{- end }}
{{- if gt (atoi $mgmt) 65535 }}
{{- fail (printf "management.port: %q rejected (expected a port number 1-65535)" $mgmt) }}
{{- end }}
{{- if or (eq $mgmt "8080") (eq $mgmt (.Values.service.port | toString)) }}
{{- fail (printf "management.port %s must differ from the API ports (container 8080, service.port %v): the actuator endpoints are open without authentication" $mgmt .Values.service.port) }}
{{- end }}
{{- end }}

{{/*
Guards for monitoring.* (templates/monitoring.yaml).
- A PodMonitor behind a NetworkPolicy that lets no namespace reach the management port scrapes nothing, and every
  alert goes silent (PCI DSS 10.7.2): monitoringNamespaces must name the Prometheus namespace.
- The PrometheusRule's PaymentMetricsAbsent matches the PodMonitor's job label: rules without the PodMonitor would
  fire for ever (or, scraped another way, be meaningless).
- The dashboard ConfigMap label is a key the Grafana dashboard sidecar watches: only grafana_dashboard-like keys, so
  a typo or a value such as grafana_datasource cannot make the sidecar load the file as something else.
- grafanaDashboard.namespace was removed (always the release namespace): refused rather than silently ignored.
*/}}
{{- define "payment-app.guardsMonitoring" -}}
{{- $m := .Values.monitoring }}
{{- if and $m.podMonitor.enabled .Values.networkPolicy.enabled (empty .Values.networkPolicy.ingress.monitoringNamespaces) }}
{{- fail "monitoring.podMonitor.enabled with networkPolicy.enabled requires networkPolicy.ingress.monitoringNamespaces (the Prometheus namespace): otherwise nothing is scraped and every alert is silent" }}
{{- end }}
{{- if and $m.prometheusRule.enabled (not $m.podMonitor.enabled) }}
{{- fail "monitoring.prometheusRule.enabled requires monitoring.podMonitor.enabled (PaymentMetricsAbsent matches the PodMonitor job label)" }}
{{- end }}
{{- if and $m.grafanaDashboard.enabled (not (regexMatch "^grafana_dashboards?(_[a-z0-9]+)*$" (toString $m.grafanaDashboard.label))) }}
{{- fail (printf "monitoring.grafanaDashboard.label: %q rejected (expected the dashboard sidecar label, e.g. grafana_dashboard)" (toString $m.grafanaDashboard.label)) }}
{{- end }}
{{- if hasKey $m.grafanaDashboard "namespace" }}
{{- fail "monitoring.grafanaDashboard.namespace was removed: the dashboard ConfigMap is always in the release namespace (let the Grafana sidecar search it)" }}
{{- end }}
{{- end }}

{{/*
Guards for the app's Postgres authentication and the separation of Workload Identity identities.
- postgres.auth: password or entra; strict (prod) requires entra.
- entra: app Workload Identity (clientId), verified TLS (caConfigMap: the token is a cleartext password inside
  TLS), Entra principal name (DB_USER), no password mounted
  (no DB_PASSWORD / DB_USER in externalSecrets.data, no DB_PASSWORD / DB_USER file in secrets.files).
- External Secrets: ESO identity (clientId) and ServiceAccount separate from the app's. If the app and ESO shared
  the identity, an app pod could read the whole Key Vault.
*/}}
{{- define "payment-app.guardsPostgresAuth" -}}
{{- $auth := .Values.postgres.auth }}
{{- $wi := .Values.serviceAccount.workloadIdentity }}
{{- $es := .Values.secrets.externalSecrets }}
{{- if not (has $auth (list "password" "entra")) }}
{{- fail (printf "postgres.auth: %q rejected (password or entra)" (toString $auth)) }}
{{- end }}
{{- if and .Values.strict (ne $auth "entra") }}
{{- fail "strict (prod): postgres.auth must be entra (Entra token of the app identity, no app password)" }}
{{- end }}
{{- if eq $auth "entra" }}
{{- if not (and $wi.enabled $wi.clientId) }}
{{- fail "postgres.auth=entra requires serviceAccount.workloadIdentity.enabled and serviceAccount.workloadIdentity.clientId (output app_identity_client_id)" }}
{{- end }}
{{- if not .Values.postgres.tls.caConfigMap }}
{{- fail "postgres.auth=entra requires postgres.tls.caConfigMap (sslmode=verify-full): the Entra token is sent as a cleartext password inside TLS, so without certificate verification a man-in-the-middle in the VNet can capture and replay it" }}
{{- end }}
{{- if not .Values.postgres.entra.principalName }}
{{- fail "postgres.auth=entra requires postgres.entra.principalName (output app_identity_name, Postgres role created by sql/002)" }}
{{- end }}
{{- range $key := list "DB_PASSWORD" "DB_USER" }}
{{- if index ($es.data | default dict) $key }}
{{- fail (printf "postgres.auth=entra: secrets.externalSecrets.data.%s must be removed (null): no app credential in Key Vault" $key) }}
{{- end }}
{{- end }}
{{- range ($.Values.secrets.files | default list) }}
{{- if has .path (list "DB_PASSWORD" "DB_USER") }}
{{- fail (printf "postgres.auth=entra: secrets.files mounts %s: no app credential in a file (DB_USER comes from postgres.entra.principalName)" .path) }}
{{- end }}
{{- end }}
{{- end }}
{{- if $es.enabled }}
{{- if not $es.workloadIdentity.clientId }}
{{- fail "secrets.externalSecrets.enabled requires secrets.externalSecrets.workloadIdentity.clientId (output eso_identity_client_id)" }}
{{- end }}
{{- if eq (toString $es.workloadIdentity.clientId) (toString $wi.clientId) }}
{{- fail "secrets.externalSecrets.workloadIdentity.clientId and serviceAccount.workloadIdentity.clientId must differ: the app never shares the External Secrets identity (Key Vault read access)" }}
{{- end }}
{{- if has $es.serviceAccountName (list .Values.serviceAccount.name "payment-migrations" "payment-migrations-eso") }}
{{- fail (printf "secrets.externalSecrets.serviceAccountName %q: expected a ServiceAccount dedicated to External Secrets (not the app's or the migrations')" (toString $es.serviceAccountName)) }}
{{- end }}
{{- end }}
{{- end }}

{{/*
Shared domains (multi-tenant hosting, public suffixes): a name or pattern under one of them would open egress to
anyone's site (e.g. *.blob.core.windows.net = every Azure storage account; even an exact name there shares the
same front-end IPs). Rejected in every environment, for fqdns, patterns and extraDnsNames. Not exhaustive
(45 suffixes, no Public Suffix List in Helm): extend as needed.
*/}}
{{- define "payment-app.sharedSuffixes" -}}
core.windows.net servicebus.windows.net database.windows.net azure-api.net azurewebsites.net azurefd.net azureedge.net trafficmanager.net cloudapp.net cloudapp.azure.com azurecontainerapps.io azurestaticapps.net cloudfront.net amazonaws.com elasticbeanstalk.com fastly.net akamaized.net edgekey.net trycloudflare.com r2.dev github.io githubusercontent.com herokuapp.com appspot.com googleusercontent.com googleapis.com firebaseapp.com web.app run.app netlify.app vercel.app pages.dev workers.dev ngrok.io ngrok-free.app fly.dev onrender.com co.uk org.uk com.au co.jp com.br co.nz co.za com.cn
{{- end }}

{{/*
FQDN filtering guards (CiliumNetworkPolicy). Exact names: lower case, at least two labels, no wildcard.
Patterns: "*." followed by at least two labels ("*.psp.com" accepted; "*", "*.com", "api.*.com" rejected).
clusterDnsNames: exact names under .cluster.local, or "*.<namespace>.svc.cluster.local".
Always: no name or pattern (fqdns, patterns, extraDnsNames) under a shared domain; config.dbUrl host checked
(payment-app.dbHostCheck).
strict (prod): filtering mandatory, at least one name, patterns only with allowPatterns, punycode (xn--) only with
allowPunycode, no reserved name (test or example TLDs, example.com / .net / .org, .internal, .home.arpa, .lan).
*/}}
{{- define "payment-app.guardsEgressFqdn" -}}
{{- $np := .Values.networkPolicy }}
{{- $fqdn := $np.egress.fqdn }}
{{- $strict := .Values.strict }}
{{- $label := `[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?` }}
{{- $nameRe := printf `^(%s\.)+[a-z]{2,63}$` $label }}
{{- $patternRe := printf `^\*\.(%s\.)+[a-z]{2,63}$` $label }}
{{- if and $fqdn.enabled (not $np.enabled) }}
{{- fail "networkPolicy.egress.fqdn.enabled requires networkPolicy.enabled (without a NetworkPolicy, outbound HTTPS is not restricted)" }}
{{- end }}
{{- range ($fqdn.fqdns | default list) }}
{{- if not (regexMatch $nameRe (toString .)) }}
{{- fail (printf "networkPolicy.egress.fqdn.fqdns: %q rejected (expected an exact lower-case DNS name, no wildcard; patterns go in fqdn.patterns)" (toString .)) }}
{{- end }}
{{- end }}
{{- range ($fqdn.patterns | default list) }}
{{- if not (regexMatch $patternRe (toString .)) }}
{{- fail (printf "networkPolicy.egress.fqdn.patterns: %q rejected (expected \"*.<domain>.<tld>\"; \"*\", \"*.com\" or a wildcard in the middle would open too much)" (toString .)) }}
{{- end }}
{{- end }}
{{- range ($fqdn.extraDnsNames | default list) }}
{{- if not (regexMatch $nameRe (toString .)) }}
{{- fail (printf "networkPolicy.egress.fqdn.extraDnsNames: %q rejected (expected an exact lower-case DNS name, no wildcard)" (toString .)) }}
{{- end }}
{{- end }}
{{- range ($fqdn.clusterDnsNames | default list) }}
{{- if not (or (regexMatch (printf `^(%s\.)+cluster\.local$` $label) (toString .)) (regexMatch (printf `^\*\.%s\.svc\.cluster\.local$` $label) (toString .))) }}
{{- fail (printf "networkPolicy.egress.fqdn.clusterDnsNames: %q rejected (expected an exact name under .cluster.local, or \"*.<namespace>.svc.cluster.local\")" (toString .)) }}
{{- end }}
{{- end }}
{{- $named := concat ($fqdn.fqdns | default list) ($fqdn.patterns | default list) ($fqdn.extraDnsNames | default list) }}
{{- $suffixes := splitList " " (include "payment-app.sharedSuffixes" .) }}
{{- range $t := $named }}
{{- $name := trimPrefix "*." (toString $t) }}
{{- range $suffix := $suffixes }}
{{- if or (eq $name $suffix) (hasSuffix (printf ".%s" $suffix) $name) }}
{{- fail (printf "networkPolicy.egress.fqdn: %q is under the shared domain %q (multi-tenant hosting): allow the PSP's own name, not a shared domain" (toString $t) $suffix) }}
{{- end }}
{{- end }}
{{- end }}
{{- if $fqdn.enabled }}
{{- include "payment-app.dbHostCheck" . }}
{{- end }}
{{- if $strict }}
{{- if not (and $np.enabled $fqdn.enabled) }}
{{- fail "strict (prod): networkPolicy.enabled and networkPolicy.egress.fqdn.enabled are required (outbound HTTPS limited to the PSP FQDNs)" }}
{{- end }}
{{- if not $fqdn.fqdns }}
{{- fail "strict (prod): networkPolicy.egress.fqdn.fqdns is empty: set the PSP API host names (e.g. --set networkPolicy.egress.fqdn.fqdns[0]=api.<psp>.com)" }}
{{- end }}
{{- if and $fqdn.patterns (not $fqdn.allowPatterns) }}
{{- fail "strict (prod): networkPolicy.egress.fqdn.patterns requires networkPolicy.egress.fqdn.allowPatterns: true (a pattern must be a deliberate choice)" }}
{{- end }}
{{- range $named }}
{{- if regexMatch `(\.(example|test|invalid|localhost|local|internal|lan)|(^|\.)example\.(com|net|org)|(^|\.)home\.arpa)$` (toString .) }}
{{- fail (printf "strict (prod): %q is a reserved name (example, test or private network), not a PSP host" (toString .)) }}
{{- end }}
{{- if and (regexMatch `(^|\.)xn--` (toString .)) (not $fqdn.allowPunycode) }}
{{- fail (printf "strict (prod): %q contains a punycode label (xn--, homograph risk): requires networkPolicy.egress.fqdn.allowPunycode: true" (toString .)) }}
{{- end }}
{{- end }}
{{- end }}
{{- end }}

{{/*
Host of config.dbUrl: jdbc:postgresql://[user[:password]@]host[:port]/database[?...]. Empty if missing.
*/}}
{{- define "payment-app.dbUrlHost" -}}
{{- $url := .Values.config.dbUrl | default "" -}}
{{- if hasPrefix "jdbc:postgresql://" $url -}}
{{- $authority := regexReplaceAll `^jdbc:postgresql://([^/?]*).*$` $url "${1}" -}}
{{- $authority = regexReplaceAll `^.*@` $authority "" -}}
{{- if hasPrefix "[" $authority -}}
{{- regexReplaceAll `^(\[[^\]]*\]).*$` $authority "${1}" -}}
{{- else -}}
{{- regexReplaceAll `:[^:]*$` $authority "" -}}
{{- end -}}
{{- end -}}
{{- end }}

{{/*
With FQDN filtering on, config.dbUrl must be a <...> placeholder (not rendered; strict rejects it), or a
jdbc:postgresql:// URL with ONE host that is an IP, a short name (resolved through the search domains: needs
clusterDnsNames) or a valid lower-case DNS name without a trailing dot. Multi-host URLs (h1,h2) are REJECTED: DNS
would only allow the first host and failover would fail silently.
*/}}
{{- define "payment-app.dbHostCheck" -}}
{{- $url := .Values.config.dbUrl | default "" -}}
{{- if not (regexMatch `^<[a-z_]+>$` $url) -}}
{{- if not (hasPrefix "jdbc:postgresql://" $url) -}}
{{- fail (printf "networkPolicy.egress.fqdn: config.dbUrl %q is not a jdbc:postgresql:// URL (the Postgres host must be allowed in DNS)" $url) -}}
{{- end -}}
{{- $authority := regexReplaceAll `^.*@` (regexReplaceAll `^jdbc:postgresql://([^/?]*).*$` $url "${1}") "" -}}
{{- if contains "," $authority -}}
{{- fail (printf "networkPolicy.egress.fqdn: multi-host config.dbUrl (%s) rejected: use a single Postgres host (Flexible Server has one name, HA fails over behind it)" $authority) -}}
{{- end -}}
{{- $host := include "payment-app.dbUrlHost" . -}}
{{- $ip := or (regexMatch `^[0-9]{1,3}(\.[0-9]{1,3}){3}$` $host) (regexMatch `^\[[0-9a-fA-F:.]+\]$` $host) -}}
{{- $short := regexMatch `^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?$` $host -}}
{{- $fqdnOk := regexMatch `^([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}$` $host -}}
{{- if not (or $ip $short $fqdnOk) -}}
{{- fail (printf "networkPolicy.egress.fqdn: config.dbUrl host %q rejected (expected an IP, a short name, or a lower-case DNS name without a trailing dot; otherwise the Cilium DNS proxy does not match it)" $host) -}}
{{- end -}}
{{- end -}}
{{- end }}

{{/* config.dbUrl host to allow in DNS: only a full DNS name (not an IP, a short name or a placeholder). */}}
{{- define "payment-app.dbHost" -}}
{{- $host := include "payment-app.dbUrlHost" . -}}
{{- if regexMatch `^([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}$` $host -}}
{{- $host -}}
{{- end -}}
{{- end }}

{{/*
DNS queries allowed by the Cilium DNS proxy (rules.dns). Any other query gets REFUSED: no DNS exfiltration to an
arbitrary domain. REFUSED also stops the glibc search list, hence ndots "1" on the pods (see deployment.yaml).
- app (psp = true): fqdns, patterns, extraDnsNames, login.microsoftonline.com (postgres.auth=entra), the Postgres
  host of config.dbUrl, clusterDnsNames;
- migration Job (psp = false): Postgres host and clusterDnsNames only.
Parameters (dict): root = chart context; psp = true for the app.
*/}}
{{- define "payment-app.dnsRules" -}}
{{- $fqdn := .root.Values.networkPolicy.egress.fqdn }}
{{- if .psp }}
{{- range ($fqdn.fqdns | default list) }}
- matchName: {{ . | quote }}
{{- end }}
{{- range ($fqdn.patterns | default list) }}
- matchPattern: {{ . | quote }}
{{- end }}
{{- range ($fqdn.extraDnsNames | default list) }}
- matchName: {{ . | quote }}
{{- end }}
{{- if or (eq .root.Values.postgres.auth "entra") .root.Values.jwt.issuer }}
- matchName: {{ include "payment-app.entraAuthorityHost" .root | quote }}
{{- end }}
{{- end }}
{{- with (include "payment-app.dbHost" .root) }}
- matchName: {{ . | quote }}
{{- end }}
{{- range ($fqdn.clusterDnsNames | default list) }}
{{- if hasPrefix "*" . }}
- matchPattern: {{ . | quote }}
{{- else }}
- matchName: {{ . | quote }}
{{- end }}
{{- end }}
{{- end }}

{{/*
rules.dns list, ready to indent. Never empty: an empty (or null) list could be read as "no L7 rule", i.e. all DNS
allowed. With no name at all, a name that cannot exist (.invalid, RFC 6761) is used, so nothing resolves.
*/}}
{{- define "payment-app.dnsRulesBlock" -}}
{{- $rules := include "payment-app.dnsRules" . | trim -}}
{{- if $rules -}}
{{- $rules -}}
{{- else -}}
- matchName: "aucun-nom-autorise.invalid"
{{- end -}}
{{- end }}

{{/*
JDBC URL. When postgres.tls.caConfigMap is set, any existing sslmode / sslrootcert (e.g. the "?sslmode=require" of
the Terraform db_url output) is REMOVED, then sslmode=verify-full&sslrootcert=... is appended, so verify-full always
wins: the server certificate is verified (CA + host name), not just encrypted.
Parameters (dict): root = chart context; app = true for the APP URL (ConfigMap), false for the migration Job.
postgres.auth=entra and app: the pgjdbc AzurePostgresqlAuthenticationPlugin is added (the Entra token becomes the
password) and channelBinding is dropped (SCRAM only); any existing authenticationPluginClassName / azure.* is
removed first. The Job always keeps password auth (payment_migrator), without the plugin.
*/}}
{{- define "payment-app.dbUrl" -}}
{{- $v := .root.Values -}}
{{- $entra := and .app (eq $v.postgres.auth "entra") -}}
{{- $url := required "config.dbUrl is required" $v.config.dbUrl -}}
{{- $strip := list -}}
{{- if $v.postgres.tls.caConfigMap }}{{ $strip = concat $strip (list "sslmode" "sslrootcert") }}{{ end -}}
{{- if $entra }}{{ $strip = concat $strip (list "channelBinding" "authenticationPluginClassName" `azure\.[A-Za-z]+`) }}{{ end -}}
{{- if $strip -}}
{{- $url = regexReplaceAll (printf "([?&])(%s)=[^&]*" (join "|" $strip)) $url "${1}" -}}
{{- $url = regexReplaceAll "([?&])&+" $url "${1}" -}}
{{- $url = trimSuffix "&" (trimSuffix "?" $url) -}}
{{- end -}}
{{- $params := list -}}
{{- if $v.postgres.tls.caConfigMap -}}
{{- $params = append $params "sslmode=verify-full&sslrootcert=/etc/postgres-ca/root.crt" -}}
{{- if and $v.postgres.tls.channelBinding (not $entra) -}}
{{- $params = append $params (printf "channelBinding=%s" $v.postgres.tls.channelBinding) -}}
{{- end -}}
{{- end -}}
{{- if $entra -}}
{{- $params = append $params (printf "authenticationPluginClassName=%s" (include "payment-app.entraPlugin" .root)) -}}
{{- end -}}
{{- if $params -}}
{{- printf "%s%s%s" $url (ternary "&" "?" (contains "?" $url)) (join "&" $params) -}}
{{- else -}}
{{- $url -}}
{{- end -}}
{{- end }}

{{/* pgjdbc plugin from azure-identity-extensions (pom dependency): Entra token (DefaultAzureCredential) as the password. */}}
{{- define "payment-app.entraPlugin" -}}
com.azure.identity.extensions.jdbc.postgresql.AzurePostgresqlAuthenticationPlugin
{{- end }}

{{/*
Entra ID host called by the app in entra mode (WorkloadIdentityCredential exchanges the ServiceAccount token for a
Postgres token; AZURE_AUTHORITY_HOST is injected by the Workload Identity webhook). Azure public cloud only. Added
to DNS and 443 in the app CiliumNetworkPolicy, never for the migration Job.
*/}}
{{- define "payment-app.entraAuthorityHost" -}}
login.microsoftonline.com
{{- end }}

{{/* Config sources imported by Spring: secret files, then the consumers rendered by the chart. */}}
{{- define "payment-app.configImport" -}}
optional:configtree:/run/secrets/payment/
{{- if .Values.consumers -}}
,optional:file:/etc/payment/config/consumers.yml
{{- end -}}
{{- end }}

{{/*
Checksum of what determines the mounted secret CONTENT (key mapping, Key Vault names). Changing these values
restarts the pods. Rotating a VALUE in Key Vault does not change the values: see the README (revocation
procedure).
*/}}
{{- define "payment-app.secretsChecksum" -}}
{{- dict "files" .Values.secrets.files "data" .Values.secrets.externalSecrets.data "migrator" .Values.secrets.externalSecrets.migratorKeys "flyway" .Values.secrets.flywayUser.enabled "name" .Values.secrets.name | toYaml | sha256sum -}}
{{- end }}
