{{/* Labels standard app.kubernetes.io/* : lisibles par Helm, Lens, les dashboards. */}}
{{- define "payment-app.labels" -}}
{{ include "payment-app.labelsBase" . }}
app.kubernetes.io/component: api
{{- end }}

{{/* Labels communs sans "component" : les objets des migrations portent component=migrations. */}}
{{- define "payment-app.labelsBase" -}}
app.kubernetes.io/name: payment-app
app.kubernetes.io/instance: {{ .Release.Name }}
app.kubernetes.io/part-of: payment-gateway-lab
app.kubernetes.io/version: {{ .Chart.AppVersion | quote }}
app.kubernetes.io/managed-by: {{ .Release.Service }}
helm.sh/chart: {{ printf "%s-%s" .Chart.Name .Chart.Version }}
{{- end }}

{{/* Selector : uniquement des labels stables (un selector de Deployment est immuable). */}}
{{- define "payment-app.selectorLabels" -}}
app.kubernetes.io/name: payment-app
app.kubernetes.io/instance: {{ .Release.Name }}
{{- end }}

{{/* Image : digest (immuable) si fourni, sinon tag. */}}
{{- define "payment-app.image" -}}
{{- if .Values.image.digest -}}
"{{ .Values.image.repository }}@{{ .Values.image.digest }}"
{{- else -}}
"{{ .Values.image.repository }}:{{ .Values.image.tag }}"
{{- end -}}
{{- end }}

{{/* Garde-fous : le chart refuse de se rendre plutôt que de déployer une configuration dangereuse. */}}
{{- define "payment-app.guards" -}}
{{- if and .Values.image.requireDigest (not (regexMatch "^sha256:[a-f0-9]{64}$" (.Values.image.digest | default ""))) }}
{{- fail "image.requireDigest : image.digest doit valoir sha256:<64 caractères hex> (ex. --set image.digest=sha256:...)" }}
{{- end }}
{{- if and (not .Values.config.allowLocalProfile) (has "local" (splitList "," (.Values.config.springProfilesActive | default "" | nospace))) }}
{{- fail "config.springProfilesActive contient \"local\" (seed de démo, CORS de dev) alors que config.allowLocalProfile est false" }}
{{- end }}
{{- if and .Values.migrations.job.enabled .Values.secrets.flywayUser.enabled }}
{{- fail "migrations.job.enabled et secrets.flywayUser.enabled sont exclusifs : les identifiants du migrateur n'ont rien à faire dans le pod de l'appli en mode Job" }}
{{- end }}
{{- if and .Values.secrets.flywayUser.enabled (not .Values.secrets.externalSecrets.enabled) }}
{{- fail "secrets.flywayUser.enabled exige secrets.externalSecrets.enabled (fichiers spring.flyway.user / spring.flyway.password produits par l'ExternalSecret)" }}
{{- end }}
{{- if and .Values.postgres.tls.required (not .Values.postgres.tls.caConfigMap) }}
{{- fail "postgres.tls.required : postgres.tls.caConfigMap est obligatoire (TLS vérifié, sslmode=verify-full), ex. --set postgres.tls.caConfigMap=postgres-ca" }}
{{- end }}
{{- if and .Values.image.requireDigest (regexMatch "<[a-z_]+>" (toYaml .Values)) }}
{{- fail (printf "valeurs non renseignées (%s) : remplacer chaque <...> par l'output Terraform correspondant" (regexFindAll "<[a-z_]+>" (toYaml .Values) -1 | uniq | join ", ")) }}
{{- end }}
{{- if and .Values.migrations.job.enabled (not .Values.serviceAccount.workloadIdentity.enabled) }}
{{- fail "migrations.job.enabled exige serviceAccount.workloadIdentity.enabled (SecretStore des migrations)" }}
{{- end }}
{{- if and .Values.migrations.job.enabled (not .Values.secrets.externalSecrets.enabled) }}
{{- fail "migrations.job.enabled exige secrets.externalSecrets.enabled (Secret payment-migrator-secrets depuis Key Vault)" }}
{{- end }}
{{- end }}

{{/*
URL JDBC. Si postgres.tls.caConfigMap est fourni : tout sslmode / sslrootcert déjà présent (ex. "?sslmode=require"
de l'output Terraform db_url) est RETIRÉ, puis sslmode=verify-full&sslrootcert=... est ajouté. verify-full l'emporte
donc toujours : le certificat du serveur est vérifié (CA + nom d'hôte), pas seulement chiffré.
*/}}
{{- define "payment-app.dbUrl" -}}
{{- $url := required "config.dbUrl est requis" .Values.config.dbUrl -}}
{{- if .Values.postgres.tls.caConfigMap -}}
{{- $url = regexReplaceAll "([?&])(sslmode|sslrootcert)=[^&]*" $url "${1}" -}}
{{- $url = regexReplaceAll "([?&])&+" $url "${1}" -}}
{{- $url = trimSuffix "&" (trimSuffix "?" $url) -}}
{{- $sep := ternary "&" "?" (contains "?" $url) -}}
{{- $cb := "" -}}
{{- with .Values.postgres.tls.channelBinding }}{{ $cb = printf "&channelBinding=%s" . }}{{ end -}}
{{- printf "%s%ssslmode=verify-full&sslrootcert=/etc/postgres-ca/root.crt%s" $url $sep $cb -}}
{{- else -}}
{{- $url -}}
{{- end -}}
{{- end }}

{{/* Sources de configuration importées par Spring : secrets en fichiers, puis consommateurs rendus par le chart. */}}
{{- define "payment-app.configImport" -}}
optional:configtree:/run/secrets/payment/
{{- if .Values.consumers -}}
,optional:file:/etc/payment/config/consumers.yml
{{- end -}}
{{- end }}

{{/*
Empreinte de ce qui détermine le CONTENU monté des secrets (correspondance des clés, noms Key Vault). Un changement
de ces values redémarre les pods. Une rotation de VALEUR dans Key Vault ne change pas les values : voir le README
(procédure de révocation).
*/}}
{{- define "payment-app.secretsChecksum" -}}
{{- dict "files" .Values.secrets.files "data" .Values.secrets.externalSecrets.data "migrator" .Values.secrets.externalSecrets.migratorKeys "flyway" .Values.secrets.flywayUser.enabled "name" .Values.secrets.name | toYaml | sha256sum -}}
{{- end }}
