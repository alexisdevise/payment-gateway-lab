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

{{/*
Garde-fous : le chart refuse de se rendre plutôt que de déployer une configuration dangereuse.
strict: true (values-azure-prod.yaml) active TOUS les garde-fous de prod : digest, pas de profil local, pas de
placeholder, TLS vérifié, default deny, egress FQDN. Il exige image.requireDigest : désactiver ce dernier ne fait
pas tomber la prod. Hors strict, image.requireDigest, postgres.tls.required et config.allowLocalProfile gardent
leur effet propre (un environnement peut en activer un sans être la prod).
*/}}
{{- define "payment-app.guards" -}}
{{- $strict := .Values.strict }}
{{- if and $strict (not .Values.image.requireDigest) }}
{{- fail "strict (prod) exige image.requireDigest: true (déploiement par digest immuable)" }}
{{- end }}
{{- if and (or $strict .Values.image.requireDigest) (not (regexMatch "^sha256:[a-f0-9]{64}$" (.Values.image.digest | default ""))) }}
{{- fail "image.requireDigest : image.digest doit valoir sha256:<64 caractères hex> (ex. --set image.digest=sha256:...)" }}
{{- end }}
{{- if and (or $strict (not .Values.config.allowLocalProfile)) (has "local" (splitList "," (.Values.config.springProfilesActive | default "" | nospace))) }}
{{- fail "config.springProfilesActive contient \"local\" (seed de démo, CORS de dev) alors que config.allowLocalProfile est false ou strict est true" }}
{{- end }}
{{- if and .Values.migrations.job.enabled .Values.secrets.flywayUser.enabled }}
{{- fail "migrations.job.enabled et secrets.flywayUser.enabled sont exclusifs : les identifiants du migrateur n'ont rien à faire dans le pod de l'appli en mode Job" }}
{{- end }}
{{- if and .Values.secrets.flywayUser.enabled (not .Values.secrets.externalSecrets.enabled) }}
{{- fail "secrets.flywayUser.enabled exige secrets.externalSecrets.enabled (fichiers spring.flyway.user / spring.flyway.password produits par l'ExternalSecret)" }}
{{- end }}
{{- if and (or $strict .Values.postgres.tls.required) (not .Values.postgres.tls.caConfigMap) }}
{{- fail "postgres.tls.required : postgres.tls.caConfigMap est obligatoire (TLS vérifié, sslmode=verify-full), ex. --set postgres.tls.caConfigMap=postgres-ca" }}
{{- end }}
{{- if and (or $strict .Values.image.requireDigest) (regexMatch "<[a-z_]+>" (toYaml .Values)) }}
{{- fail (printf "valeurs non renseignées (%s) : remplacer chaque <...> par l'output Terraform correspondant" (regexFindAll "<[a-z_]+>" (toYaml .Values) -1 | uniq | join ", ")) }}
{{- end }}
{{- if and $strict (not (and .Values.networkPolicy.enabled .Values.networkPolicy.defaultDeny)) }}
{{- fail "strict (prod) : networkPolicy.enabled et networkPolicy.defaultDeny sont obligatoires (refus par défaut dans le namespace)" }}
{{- end }}
{{- include "payment-app.guardsEgressFqdn" . }}
{{- if and .Values.migrations.job.enabled (not .Values.serviceAccount.workloadIdentity.enabled) }}
{{- fail "migrations.job.enabled exige serviceAccount.workloadIdentity.enabled (SecretStore des migrations)" }}
{{- end }}
{{- if and .Values.migrations.job.enabled (not .Values.secrets.externalSecrets.enabled) }}
{{- fail "migrations.job.enabled exige secrets.externalSecrets.enabled (Secret payment-migrator-secrets depuis Key Vault)" }}
{{- end }}
{{- end }}

{{/*
Domaines mutualisés (hébergement multi-locataire, suffixes publics) : un nom ou un motif sous l'un d'eux ouvrirait
l'egress vers les sites de n'importe qui (ex. *.blob.core.windows.net = tous les comptes de stockage Azure, et même
un nom exact y est partagé : mêmes IP frontales). Refusés dans tous les environnements, pour fqdns, patterns et
extraDnsNames. Liste non exhaustive (45 suffixes, pas de Public Suffix List dans Helm) : à compléter au besoin.
*/}}
{{- define "payment-app.sharedSuffixes" -}}
core.windows.net servicebus.windows.net database.windows.net azure-api.net azurewebsites.net azurefd.net azureedge.net trafficmanager.net cloudapp.net cloudapp.azure.com azurecontainerapps.io azurestaticapps.net cloudfront.net amazonaws.com elasticbeanstalk.com fastly.net akamaized.net edgekey.net trycloudflare.com r2.dev github.io githubusercontent.com herokuapp.com appspot.com googleusercontent.com googleapis.com firebaseapp.com web.app run.app netlify.app vercel.app pages.dev workers.dev ngrok.io ngrok-free.app fly.dev onrender.com co.uk org.uk com.au co.jp com.br co.nz co.za com.cn
{{- end }}

{{/*
Garde-fous du filtrage FQDN (CiliumNetworkPolicy). Noms exacts : minuscules, au moins deux labels, pas de joker.
Motifs : "*." suivi d'au moins deux labels ("*.psp.com" accepté ; "*", "*.com", "api.*.com" refusés).
clusterDnsNames : noms exacts sous .cluster.local, ou "*.<namespace>.svc.cluster.local".
Toujours : aucun nom ni motif (fqdns, patterns, extraDnsNames) sous un domaine mutualisé ; hôte de config.dbUrl
vérifié (payment-app.dbHostCheck).
strict (prod) : filtrage obligatoire, au moins un nom, motifs seulement avec allowPatterns, punycode (xn--)
seulement avec allowPunycode, aucun nom réservé (TLD de test ou d'exemple, example.com / .net / .org, .internal,
.home.arpa, .lan).
*/}}
{{- define "payment-app.guardsEgressFqdn" -}}
{{- $np := .Values.networkPolicy }}
{{- $fqdn := $np.egress.fqdn }}
{{- $strict := .Values.strict }}
{{- $label := `[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?` }}
{{- $nameRe := printf `^(%s\.)+[a-z]{2,63}$` $label }}
{{- $patternRe := printf `^\*\.(%s\.)+[a-z]{2,63}$` $label }}
{{- if and $fqdn.enabled (not $np.enabled) }}
{{- fail "networkPolicy.egress.fqdn.enabled exige networkPolicy.enabled (sans NetworkPolicy, le HTTPS sortant n'est pas restreint)" }}
{{- end }}
{{- range ($fqdn.fqdns | default list) }}
{{- if not (regexMatch $nameRe (toString .)) }}
{{- fail (printf "networkPolicy.egress.fqdn.fqdns : %q refusé (nom DNS exact en minuscules attendu, sans joker ; un motif va dans fqdn.patterns)" (toString .)) }}
{{- end }}
{{- end }}
{{- range ($fqdn.patterns | default list) }}
{{- if not (regexMatch $patternRe (toString .)) }}
{{- fail (printf "networkPolicy.egress.fqdn.patterns : %q refusé (forme \"*.<domaine>.<tld>\" attendue ; \"*\", \"*.com\" ou un joker au milieu ouvriraient trop)" (toString .)) }}
{{- end }}
{{- end }}
{{- range ($fqdn.extraDnsNames | default list) }}
{{- if not (regexMatch $nameRe (toString .)) }}
{{- fail (printf "networkPolicy.egress.fqdn.extraDnsNames : %q refusé (nom DNS exact en minuscules attendu, sans joker)" (toString .)) }}
{{- end }}
{{- end }}
{{- range ($fqdn.clusterDnsNames | default list) }}
{{- if not (or (regexMatch (printf `^(%s\.)+cluster\.local$` $label) (toString .)) (regexMatch (printf `^\*\.%s\.svc\.cluster\.local$` $label) (toString .))) }}
{{- fail (printf "networkPolicy.egress.fqdn.clusterDnsNames : %q refusé (nom exact sous .cluster.local, ou \"*.<namespace>.svc.cluster.local\")" (toString .)) }}
{{- end }}
{{- end }}
{{- $named := concat ($fqdn.fqdns | default list) ($fqdn.patterns | default list) ($fqdn.extraDnsNames | default list) }}
{{- $suffixes := splitList " " (include "payment-app.sharedSuffixes" .) }}
{{- range $t := $named }}
{{- $name := trimPrefix "*." (toString $t) }}
{{- range $suffix := $suffixes }}
{{- if or (eq $name $suffix) (hasSuffix (printf ".%s" $suffix) $name) }}
{{- fail (printf "networkPolicy.egress.fqdn : %q est sous le domaine mutualisé %q (hébergement multi-locataire) : autoriser le nom propre du PSP, pas un domaine partagé" (toString $t) $suffix) }}
{{- end }}
{{- end }}
{{- end }}
{{- if $fqdn.enabled }}
{{- include "payment-app.dbHostCheck" . }}
{{- end }}
{{- if $strict }}
{{- if not (and $np.enabled $fqdn.enabled) }}
{{- fail "strict (prod) : networkPolicy.enabled et networkPolicy.egress.fqdn.enabled sont obligatoires (HTTPS sortant limité aux FQDN des PSP)" }}
{{- end }}
{{- if not $fqdn.fqdns }}
{{- fail "strict (prod) : networkPolicy.egress.fqdn.fqdns est vide : renseigner les noms d'hôte des API des PSP (ex. --set networkPolicy.egress.fqdn.fqdns[0]=api.<psp>.com)" }}
{{- end }}
{{- if and $fqdn.patterns (not $fqdn.allowPatterns) }}
{{- fail "strict (prod) : networkPolicy.egress.fqdn.patterns exige networkPolicy.egress.fqdn.allowPatterns: true (un motif est un choix délibéré)" }}
{{- end }}
{{- range $named }}
{{- if regexMatch `(\.(example|test|invalid|localhost|local|internal|lan)|(^|\.)example\.(com|net|org)|(^|\.)home\.arpa)$` (toString .) }}
{{- fail (printf "strict (prod) : %q est un nom réservé (exemple, test ou réseau privé), pas l'hôte d'un PSP" (toString .)) }}
{{- end }}
{{- if and (regexMatch `(^|\.)xn--` (toString .)) (not $fqdn.allowPunycode) }}
{{- fail (printf "strict (prod) : %q contient un label punycode (xn--, risque d'homographe) : exige networkPolicy.egress.fqdn.allowPunycode: true" (toString .)) }}
{{- end }}
{{- end }}
{{- end }}
{{- end }}

{{/*
Hôte de config.dbUrl : jdbc:postgresql://[utilisateur[:mot de passe]@]hôte[:port]/base[?...]. Vide si absent.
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
Filtrage FQDN actif : config.dbUrl doit être un placeholder <...> (non rendu ; strict le refuse), ou une URL
jdbc:postgresql:// à UN seul hôte qui soit une IP, un nom court (résolu par les domaines de recherche : exige
clusterDnsNames) ou un nom DNS valide en minuscules sans point final. Les URL multi-hôtes (h1,h2) sont REFUSÉES :
le DNS n'autoriserait que le premier et le basculement échouerait sans bruit.
*/}}
{{- define "payment-app.dbHostCheck" -}}
{{- $url := .Values.config.dbUrl | default "" -}}
{{- if not (regexMatch `^<[a-z_]+>$` $url) -}}
{{- if not (hasPrefix "jdbc:postgresql://" $url) -}}
{{- fail (printf "networkPolicy.egress.fqdn : config.dbUrl %q n'est pas une URL jdbc:postgresql:// (hôte Postgres à autoriser dans le DNS)" $url) -}}
{{- end -}}
{{- $authority := regexReplaceAll `^.*@` (regexReplaceAll `^jdbc:postgresql://([^/?]*).*$` $url "${1}") "" -}}
{{- if contains "," $authority -}}
{{- fail (printf "networkPolicy.egress.fqdn : config.dbUrl à plusieurs hôtes (%s) refusée : un seul hôte Postgres (Flexible Server : un seul nom, la HA bascule derrière)" $authority) -}}
{{- end -}}
{{- $host := include "payment-app.dbUrlHost" . -}}
{{- $ip := or (regexMatch `^[0-9]{1,3}(\.[0-9]{1,3}){3}$` $host) (regexMatch `^\[[0-9a-fA-F:.]+\]$` $host) -}}
{{- $short := regexMatch `^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?$` $host -}}
{{- $fqdnOk := regexMatch `^([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}$` $host -}}
{{- if not (or $ip $short $fqdnOk) -}}
{{- fail (printf "networkPolicy.egress.fqdn : hôte de config.dbUrl %q refusé (IP, nom court, ou nom DNS en minuscules sans point final attendu : sinon le proxy DNS de Cilium ne le reconnaît pas)" $host) -}}
{{- end -}}
{{- end -}}
{{- end }}

{{/* Hôte de config.dbUrl à autoriser dans le DNS : seulement un nom DNS complet (ni IP, ni nom court, ni placeholder). */}}
{{- define "payment-app.dbHost" -}}
{{- $host := include "payment-app.dbUrlHost" . -}}
{{- if regexMatch `^([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}$` $host -}}
{{- $host -}}
{{- end -}}
{{- end }}

{{/*
Requêtes DNS autorisées par le proxy DNS de Cilium (rules.dns). Toute autre requête reçoit REFUSED : pas
d'exfiltration par DNS vers un domaine quelconque. REFUSED arrête aussi la liste de recherche de glibc : d'où
ndots "1" obligatoire sur les pods (voir deployment.yaml).
- appli (psp = true) : fqdns, patterns, extraDnsNames, hôte Postgres de config.dbUrl, clusterDnsNames ;
- Job de migration (psp = false) : hôte Postgres et clusterDnsNames seulement.
Paramètres (dict) : root = contexte du chart ; psp = true pour l'appli.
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
Liste rules.dns prête à indenter. Jamais vide : une liste vide (ou nulle) pourrait être lue comme « pas de règle
L7 », donc tout le DNS permis. Sans aucun nom, un nom qui ne peut pas exister (.invalid, RFC 6761) : rien ne se
résout.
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
