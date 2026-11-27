{{/* Labels standard app.kubernetes.io/* : lisibles par Helm, Lens, les dashboards. */}}
{{- define "payment-app.labels" -}}
app.kubernetes.io/name: payment-app
app.kubernetes.io/instance: {{ .Release.Name }}
app.kubernetes.io/component: api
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
{{- if and .Values.migrations.job.enabled (not .Values.serviceAccount.workloadIdentity.enabled) }}
{{- fail "migrations.job.enabled exige serviceAccount.workloadIdentity.enabled (SecretStore des migrations)" }}
{{- end }}
{{- if and .Values.migrations.job.enabled (not .Values.secrets.externalSecrets.enabled) }}
{{- fail "migrations.job.enabled exige secrets.externalSecrets.enabled (Secret payment-migrator-secrets depuis Key Vault)" }}
{{- end }}
{{- end }}
