# Chart Helm `payment-app`

Déploie **l'appli seule** : Deployment (sans `replicas`, piloté par le HPA), Service, HPA, PDB, ServiceAccount,
ConfigMap, NetworkPolicy et, sur Azure, `SecretStore` + `ExternalSecret` (Key Vault → Secret `payment-secrets`) et
`CiliumNetworkPolicy` (HTTPS sortant vers les seuls FQDN des PSP).

- **Secrets en fichiers, jamais en variables d'environnement** : le Secret est monté en lecture seule sous
  `/run/secrets/payment` (mode `0440`, groupe `fsGroup` 10001) et lu par Spring
  (`SPRING_CONFIG_IMPORT=optional:configtree:/run/secrets/payment/`, nom du fichier = nom de la propriété).
  `secrets.files` renomme les clés du Secret local (`POSTGRES_USER` → `DB_USER`...) ; sur Azure, les clés produites
  par l'ExternalSecret sont déjà les noms de fichiers (`payment.crypto.keys.<keyId>`, `API_KEY_SHA256_*`) et l'appli
  n'a plus de mot de passe Postgres (`postgres.auth: entra`, voir plus bas).
  Mode `0440` et non `0400` : les fichiers appartiennent à root, l'appli (uid 10001) les lit par le groupe.
- **Actuator sur le port 8081** (`management.port`) : probes sur ce port, Service limité à 8080 (port 8081 optionnel
  `service.metricsPort.enabled`), NetworkPolicy n'ouvrant 8081 qu'aux `networkPolicy.ingress.monitoringNamespaces`.
  Les probes du kubelet ne sont pas soumises aux NetworkPolicy.
- **Consommateurs** (`consumers`, non secrets) rendus dans `/etc/payment/config/consumers.yml` ; le SHA-256 de la clé
  API de chacun reste un fichier de secret (`apiKeyFile`). Vide = déclarés par le profil Spring (`local`).
- **TLS Postgres vérifié** (`postgres.tls.caConfigMap`) : la ConfigMap `root.crt` est montée sous `/etc/postgres-ca`
  et l'URL JDBC passe en `sslmode=verify-full&sslrootcert=...` (tout `sslmode` / `sslrootcert` existant, comme le
  `?sslmode=require` de l'output Terraform, est retiré : verify-full l'emporte).

## Ce chart remplace la partie appli de `deploy/k8s/k8s-local.yml`

Les deux définissent les mêmes objets (`payment-app`, NetworkPolicy...) : **ne pas appliquer les deux**.
En local avec le chart, Postgres vient d'ailleurs :

- **docker compose** : `docker compose up -d postgres`, puis `--set config.dbUrl=jdbc:postgresql://host.docker.internal:5432/payment_db`
  et `--set waitForPostgres.host=host.docker.internal` ;
- **ou la seule section Postgres de `k8s-local.yml`** (Service headless + StatefulSet + leur NetworkPolicy),
  extraite dans un fichier à part et appliquée avant le chart.

Le Secret `payment-secrets` est créé depuis `.env` comme avec `launchK8s.cmd` :

```powershell
kubectl create secret generic payment-secrets -n payment --from-env-file=.env
helm upgrade --install payment-app deploy/helm/payment-app -n payment
```

### Testé en local (2026-11-28, Docker Desktop kind, 3 nodes)

Installé dans un namespace à part, `payment-helm`, pour cohabiter avec le déploiement de `launchK8s.cmd` dans
`payment` : image `payment-gateway-lab:batch3` (tag distinct, importée dans les 3 nodes), Secret depuis `.env`,
section Postgres de `k8s-local.yml` avec `namespace: payment-helm`, puis
`helm upgrade --install payment-app deploy/helm/payment-app -n payment-helm --set service.type=ClusterIP --set image.tag=batch3 --wait`
(ClusterIP : le LoadBalancer de `payment` occupe déjà le port 8080) et `kubectl port-forward svc/payment-app 18080:8080`.

| Vérification | Résultat |
|---|---|
| Job migrate-only (même conteneur que le hook, Secret ordinaire à la place d'External Secrets) sur base vide | `Complete`, code de sortie 0, 2 migrations appliquées, pas de serveur web |
| 3 pods `Ready`, répartis sur les nodes | OK |
| Variables d'environnement du conteneur : `DB_PASSWORD`, `DB_USER`, `CRYPTO`, `API_KEY` | aucune |
| Fichiers `/run/secrets/payment/*` (`-r--r----- root app`), lisibles par l'uid 10001 | OK (6 fichiers) |
| Probes (startup, readiness, liveness) sur le port `management` ; `:8081/actuator/health/readiness` | 200, 0 redémarrage |
| `/actuator/health` sur 8080 (pod et Service) | 404 |
| Parcours du README : autorisation `ECOMMERCE`, rejeu de la même `Idempotency-Key`, capture, remboursement partiel | `AUTHORIZED` 201 → 200 → `CAPTURED` → remboursement 1000 enregistré |
| Isolation : autre marchand sur ce paiement / clé `ECOMMERCE` sur l'API marchand | 404 / 403 |
| NetworkPolicy, depuis un pod du namespace `default` : 8080 / 8081 de l'appli | ouvert / bloqué |
| Redémarrage avec `SPRING_FLYWAY_ENABLED=false` (comme en mode Job) | 3 pods `Ready`, aucune ligne Flyway |
| Logs de l'appli : aucune donnée du payload consommateur, aucun secret | OK |

Non testé en local : le hook Helm du mode Job et External Secrets (exigent Workload Identity, donc Azure), le TLS
verify-full (pas de CA sur le Postgres local).
Nettoyage : `helm uninstall payment-app -n payment-helm` puis `kubectl delete namespace payment-helm`.

## Sur Azure

`values-azure-dev.yaml` (et `values-azure-prod.yaml` en plus pour la prod) : chaque valeur vient d'un output
Terraform. Prérequis : la ConfigMap `postgres-ca` (bundle des CA Azure, créée par la plateforme, dev et prod),
External Secrets Operator dans le cluster, le webhook Workload Identity (activé par
`workload_identity_enabled` du module AKS), et `kubectl apply -f deploy/k8s/addons/azure-monitor-agentconfig.yml`
(pas de collecte des variables d'environnement par Container Insights).

## Postgres sans mot de passe (Entra ID)

`postgres.auth: entra` (`values-azure-*.yaml`, obligatoire en prod) ; `password` par défaut (kind local).

| | Appli (`payment-app`) | External Secrets (`payment-eso`, `payment-migrations-eso`) |
|---|---|---|
| Identité Azure | `id-<env>-app` : `serviceAccount.workloadIdentity.clientId` (output `app_identity_client_id`) | `id-<env>-eso` : `secrets.externalSecrets.workloadIdentity.clientId` (output `eso_identity_client_id`) |
| Droits | rôle Postgres membre de `payment_app` (DML), **aucun** rôle Key Vault | « Key Vault Secrets User » sur le coffre de l'appli |
| Pods | ceux de l'appli (label `azure.workload.identity/use: "true"`) | aucun : ESO demande le token du ServiceAccount (`serviceAccountRef`) |

Le chart refuse deux identités égales et un ServiceAccount ESO égal à celui de l'appli : sinon un pod de l'appli
pourrait lire tout Key Vault. Avant cette version, ESO utilisait le ServiceAccount de l'appli.

En mode `entra` :
- l'URL JDBC de l'**appli** reçoit
  `authenticationPluginClassName=com.azure.identity.extensions.jdbc.postgresql.AzurePostgresqlAuthenticationPlugin`
  (`com.azure:azure-identity-extensions`, version épinglée dans le pom) : à chaque **ouverture** de connexion, le
  plugin demande un token Entra (portée `https://ossrdbms-aad.database.windows.net/.default`) et l'envoie comme mot
  de passe. Pas de `channelBinding` dans cette URL : le token est envoyé en clair dans TLS (pas de SCRAM, rien à
  lier). L'URL du **Job de migration** ne change pas : `payment_migrator` garde son mot de passe (SCRAM,
  `channelBinding`) ;
- `DB_USER` = `postgres.entra.principalName` (output `app_identity_name`) dans la ConfigMap : un nom de rôle, pas un
  secret. Aucun `DB_PASSWORD` : refus de `DB_PASSWORD` / `DB_USER` dans `secrets.externalSecrets.data` et dans
  `secrets.files` ;
- `AZURE_TOKEN_CREDENTIALS=WorkloadIdentityCredential` : `DefaultAzureCredential` n'essaie que Workload Identity
  (pas de repli vers l'identité du node par l'IMDS, ni vers une CLI) ;
- egress FQDN : `login.microsoftonline.com` (nom exact) est ajouté seul aux règles DNS et 443 de la
  CiliumNetworkPolicy de l'appli, jamais à celle du Job. C'est le seul nom nécessaire : Workload Identity échange le
  token du ServiceAccount (fichier projeté par le webhook) auprès de `AZURE_AUTHORITY_HOST`
  (`https://login.microsoftonline.com/`) ; l'IMDS (`169.254.169.254`) ne sert qu'aux identités managées du node et
  reste bloqué. Non vérifié sur un vrai cluster : si MSAL appelait un autre alias (`login.microsoft.com`,
  `login.windows.net`) pour la découverte d'instance, il recevrait `REFUSED` (à contrôler dans les journaux du
  proxy DNS de Cilium au premier déploiement).

**Durée de vie du token et pool de connexions.** Postgres ne vérifie le token qu'à l'**ouverture** de la connexion :
une connexion ouverte survit à l'expiration de son token ; seules les nouvelles connexions ont besoin d'un token
frais. Le plugin garde l'objet credential en cache (`CachingTokenCredentialProvider`, statique) et `azure-identity`
garde le token dans le cache MSAL : il est réutilisé tant qu'il expire dans plus de 5 minutes (`REFRESH_OFFSET`),
puis un nouveau est demandé à Entra ID à la connexion suivante. Pas de rafraîchissement en tâche de fond : le
renouvellement a lieu quand le pool ouvre une connexion. Le profil `azure` fixe Hikari `maxLifetime` à 30 min
(défaut de Hikari, rendu explicite) : chaque connexion est remplacée au plus tard après 30 min, ce qui borne la
durée pendant laquelle un principal désactivé ou supprimé garde l'accès par une connexion ouverte. Un token capturé
reste rejouable jusqu'à son `exp`, quel que soit `maxLifetime` : un token Workload Identity peut durer jusqu'à
environ 24 h, durée à mesurer (`exp - iat`) au premier déploiement. **Panne d'Entra ID = panne de la base pour l'appli** : les connexions
ouvertes continuent jusqu'à leur recyclage, les nouvelles échouent.

Vérifié hors Azure par `AzureEntraAuthenticationTest` (Testcontainers) : un Postgres local en auth par mot de passe
en clair (comme Azure pour les tokens Entra), un rôle dont le mot de passe est un faux token, et un `TokenCredential`
de test branché par la propriété du plugin `azure.tokenCredentialProviderClassName` (interface d'un paquet
`implementation`, donc interne à la bibliothèque) : le plugin envoie bien le token comme mot de passe, avec la portée
Postgres d'Azure, un autre token est refusé, et le profil `azure` démarre sans aucun `DB_PASSWORD`.
`AzureIdentityHttpStackTest` vérifie que la pile HTTP d'`azure-identity` (Netty) fonctionne avec les versions
imposées par le BOM Spring Boot. Rôle Postgres : `deploy/terraform/sql/002-app-entra-principal.sql`.

## Migrations Flyway

Deux modes, exclusifs (le chart refuse les deux à la fois) :

- `secrets.flywayUser.enabled` : Flyway tourne dans le pod de l'appli avec le rôle `payment_migrator`. Simple, mais
  les identifiants DDL sont dans chaque pod.
- `migrations.job.enabled` (activé dans `values-azure-*.yaml`) : Job hook Helm (`pre-install,pre-upgrade`) avec son
  ServiceAccount (sans Workload Identity) et son Secret `payment-migrator-secrets` ; ServiceAccount, SecretStore,
  ExternalSecret et NetworkPolicy des migrations sont eux aussi des hooks, créés avant le Job ; l'appli démarre avec
  `SPRING_FLYWAY_ENABLED=false` et ne voit jamais ces identifiants. Le Job lance l'image en mode **migrate-only**
  (`PAYMENT_MIGRATE_ONLY=true`, classe `MigrateOnlyApplication`) : contexte minimal DataSource + Flyway, sans
  serveur web, ni clés, ni consommateurs, sortie 0 / 1. Vérifié par `MigrateOnlyApplicationTest` (Testcontainers)
  et sur kind (tableau ci-dessus).

Fonctionnement du mode Job : le Job **et tout ce dont il dépend** (ServiceAccount sans Workload Identity,
ServiceAccount + `SecretStore` dédiés à External Secrets, `ExternalSecret` du migrateur, NetworkPolicy) sont des
hooks `pre-install,pre-upgrade` : ils sont créés avant les ressources de la release, au premier install comme au
passage du mode 1 au mode 2. Le Job lit `config.dbUrl` et le profil dans les values de la release en cours (pas
dans la ConfigMap de l'appli, encore celle de la release précédente en pre-upgrade).

Limites connues du mode Job :
- **`--timeout`** : Helm attend la fin du Job ; le prendre supérieur à `migrations.job.activeDeadlineSeconds`
  (900 s par défaut, synchronisation d'External Secrets comprise), ex. `--timeout 20m`.
- **Nettoyage** : ExternalSecret (et son Secret), SecretStore et ServiceAccount d'External Secrets des migrations
  sont supprimés après un passage réussi (`hook-succeeded`, à confirmer sur un vrai cluster). **Après un échec**
  seulement, ils restent (`helm uninstall` ne suit pas les hooks) : supprimer à la main les objets de label
  `app.kubernetes.io/component=migrations`.
- Terraform crée l'identité fédérée `payment-migrations-eso` nécessaire au `SecretStore` des migrations.

## Rotation et révocation des secrets

Le pod lit ses secrets en fichiers au démarrage. L'annotation `checksum/secrets` redémarre les pods quand la
**correspondance** des secrets change dans les values (`secrets.files`, `externalSecrets.data`, noms Key Vault).
Une nouvelle **valeur** dans Key Vault (rotation, révocation d'une clé API) ne change pas les values : External
Secrets met à jour le Secret à son prochain `refreshInterval` (1 h), mais l'appli garde l'ancienne valeur en mémoire.
Procédure :

1. changer la valeur dans Key Vault ;
2. forcer la synchronisation : `kubectl annotate externalsecret payment-secrets -n payment force-sync=$(date +%s) --overwrite` ;
3. redémarrer : `kubectl rollout restart deployment/payment-app -n payment` (PDB : au moins 2 pods restent servis).

Automatisation possible : [Reloader](https://github.com/stakater/Reloader) (annotation sur le Deployment).

## Changement de profil : base neuve obligatoire

Le profil `local` applique aussi la migration répétable `db/seed` (contrats PSP de démo). Une base migrée en `local`
puis démarrée en `azure` échoue à la validation Flyway (migration appliquée introuvable). Passer de `local` à
`azure` demande une **base neuve** ; on n'ajoute volontairement pas `ignore-migration-patterns`.

## Garde-fous du rendu

- **`strict: true`** (`values-azure-prod.yaml`) : un seul drapeau pour la prod, qui active tous les garde-fous
  ci-dessous (digest, profil, placeholders, TLS vérifié, default deny, egress FQDN, `postgres.auth: entra`)
  quelles que soient les autres
  valeurs, et exige `image.requireDigest: true` : `--set image.requireDigest=false` ne fait plus tomber les
  garde-fous de prod, il est refusé.
- `image.requireDigest: true` (ou `strict`) : refus sans `image.digest` au format `sha256:<64 hex>`. Rendre les
  values de prod demande donc `--set image.digest=sha256:...`.
- `config.allowLocalProfile: false` (ou `strict`) : refus d'un profil Spring contenant `local`.
- `postgres.tls.required: true` (ou `strict`) : refus sans `postgres.tls.caConfigMap` (TLS vérifié obligatoire) ;
  rendre les values de prod demande donc aussi `--set postgres.tls.caConfigMap=<ConfigMap>`. L'URL ajoute
  `channelBinding=require` (`postgres.tls.channelBinding`, pgjdbc 42.7.4).
- `strict` ou `image.requireDigest` : refus de toute valeur restée `<...>` (outputs Terraform non reportés).
  `strict` : `networkPolicy.enabled` + `networkPolicy.defaultDeny` obligatoires.
- **Bris de glace** : `--set strict=false`, ou un rendu sans `values-azure-prod.yaml`, désactive d'un coup tous les
  garde-fous de prod. C'est voulu (décision d'un opérateur, en incident) ; rien dans le chart ne peut l'empêcher.
  Le contrôle côté cluster (label du namespace lu par `lookup`, ou admission Kyverno / Azure Policy) est au
  backlog (ADR-0006).
- `secrets.flywayUser.enabled` exige `secrets.externalSecrets.enabled` ; exclusif avec `migrations.job.enabled`.
- `postgres.auth` : `password` ou `entra`. `entra` exige `serviceAccount.workloadIdentity.enabled` + `clientId`,
  `postgres.entra.principalName` et `postgres.tls.caConfigMap` (dev compris : le token Entra est un mot de passe en
  clair dans TLS, `sslmode=require` sans vérification du certificat le laisserait capturer et rejouer), et refuse `DB_PASSWORD` / `DB_USER` dans `secrets.externalSecrets.data` ou
  `secrets.files`. `secrets.externalSecrets.enabled` exige `secrets.externalSecrets.workloadIdentity.clientId`,
  différent de celui de l'appli, et un `serviceAccountName` qui n'est ni celui de l'appli ni ceux des migrations.
- `consumers[].apiKeyFile` doit être de la forme `API_KEY_SHA256_<NOM>` (un nom de fichier, jamais une valeur).
- `networkPolicy.egress.fqdn` : `fqdns` et `extraDnsNames` n'acceptent que des noms exacts en minuscules (pas de
  joker) ; `patterns` n'accepte que `*.<domaine>.<tld>` (`*`, `*.com`, `api.*.com`, `**.x.com` refusés) ;
  `clusterDnsNames` que des noms sous `.cluster.local` ou `*.<ns>.svc.cluster.local`. Dans tous les
  environnements : aucun nom ni motif (`fqdns`, `patterns`, `extraDnsNames`) sous un **domaine mutualisé**
  (`core.windows.net`, `database.windows.net`, `azure-api.net`, `cloudfront.net`, `fastly.net`, `amazonaws.com`,
  `github.io`, `herokuapp.com`, `co.uk`... 45 suffixes, liste `payment-app.sharedSuffixes`).
  Avec `strict` (prod) : `fqdn.enabled` obligatoire, au moins un nom dans `fqdns`, `patterns` seulement avec
  `allowPatterns: true`, labels punycode (`xn--`) seulement avec `allowPunycode: true`, et aucun nom réservé (`.example`, `.test`, `.invalid`, `.localhost`, `.local`, `.internal`,
  `.lan`, `.home.arpa`, `example.com` / `.net` / `.org`) : rendre les values de prod demande donc aussi
  `--set networkPolicy.egress.fqdn.fqdns[0]=<hôte de l'API du PSP>`.

## Points de sécurité

- **Namespace** : le chart ne le crée pas. Il doit porter le label Pod Security Admission
  `pod-security.kubernetes.io/enforce: restricted` (le Deployment le respecte : non-root, seccomp, pas de
  capabilities, rootfs en lecture seule).
- **Images** : en prod, déployer par `image.digest`. Au backlog : signature des images (Notation) et
  vérification à l'admission (Ratify + Azure Policy).
- **NetworkPolicy** : entrée 8080 depuis l'ingress controller, sortie DNS, Postgres et HTTPS. Le HTTPS sortant
  dépend de `networkPolicy.egress.fqdn.enabled` :
  - `false` (défaut, kind local sans CRD Cilium) : HTTPS vers Internet (`0.0.0.0/0` hors plages privées et IMDS) ;
  - `true` (`values-azure-dev.yaml`, `values-azure-prod.yaml`) : la règle Internet n'est **pas** rendue et une
    `CiliumNetworkPolicy` (`payment-app-egress-fqdn`) n'autorise 443/TCP que vers `fqdns` (`matchName`) et
    `patterns` (`matchPattern`). Les politiques Kubernetes et Cilium s'additionnent (union des autorisations) :
    garder la règle Internet rendrait le filtrage par nom inutile. La même politique fait passer le DNS vers
    CoreDNS par le proxy DNS de Cilium, qui associe les noms autorisés aux IP résolues. Exige Cilium avec filtrage
    FQDN : sur AKS, ACNS sécurité (`aks_fqdn_filtering_enabled` de Terraform, payant).
  - **DNS restreint** : `rules.dns` ne laisse résoudre que `fqdns`, `patterns`, `fqdn.extraDnsNames` (appli
    seulement), l'hôte Postgres extrait de `config.dbUrl` (ignoré tant que c'est un placeholder `<...>` ou une IP :
    en dev, reporter l'output `db_url`) et `fqdn.clusterDnsNames` (vide sur Azure : l'appli ne résout aucun nom
    du cluster, et un Service ExternalName ferait suivre un nom quelconque par CoreDNS) ; tout autre nom reçoit
    `REFUSED` (pas d'exfiltration par DNS vers un domaine quelconque). Liste jamais vide : sans aucun nom, un nom
    `.invalid` impossible est rendu (une liste vide pourrait se lire « tout le DNS »). L'hôte de `config.dbUrl`
    est vérifié quand le filtrage est actif : IP, nom court, ou nom DNS en minuscules sans point final, après un
    éventuel `utilisateur:motdepasse@` ; une URL à plusieurs hôtes (`h1,h2`) est **refusée** (le DNS n'autoriserait
    que le premier). Pour que cette liste soit la seule règle DNS, la NetworkPolicy n'autorise **plus** le port 53
    dans ce mode (une autorisation L4 du port 53 rendrait toutes les requêtes permises). Le Job de migration a sa
    propre `CiliumNetworkPolicy` (`payment-migrations-dns`, hook) : DNS limité à Postgres et au cluster, aucun
    HTTPS (`extraDnsNames` ne s'y applique pas). Les pods passent en `dnsConfig.options ndots: "1"`, et c'est
    **obligatoire** : le proxy répond `REFUSED` aux noms non autorisés et glibc arrête la liste de recherche sur
    `REFUSED`. Avec `ndots: 5` (défaut), `psql-x.postgres.database.azure.com` serait d'abord demandé en
    `psql-x...azure.com.payment.svc.cluster.local`, refusé, et ne serait jamais résolu. Seuls marchent les FQDN
    autorisés, et les noms courts d'un namespace dont `*.<ns>.svc.cluster.local` est dans `clusterDnsNames`.
  - **Source de la liste** : les hôtes appelés par les connecteurs PSP (`src/main/java/.../adapter/out/psp`). Le
    seul PSP actuel, `SANDBOX`, est simulé dans le processus (`SimulatedSandboxPspApi`) : l'appli n'appelle aucun
    hôte externe, la liste de dev est donc vide (aucun HTTPS sortant autorisé) et celle de prod est à renseigner
    (le rendu échoue tant qu'elle est vide). Chaque nouveau connecteur HTTP ajoute le nom d'hôte de son URL d'API.
  - **Hébergement mutualisé** : un PSP servi depuis un domaine partagé (`*.azurewebsites.net`, un bucket
    `*.s3.amazonaws.com`, une distribution `*.cloudfront.net`...) est refusé, même en nom exact : ses IP frontales
    servent aussi les sites d'autres clients. Demander au PSP son domaine propre (`api.<psp>.com`). La liste des
    domaines mutualisés n'est pas exhaustive (pas de Public Suffix List dans Helm).
  - **Limites** : filtrage fondé sur le DNS (une IP apprise reste autorisée le temps du TTL) ; un PSP derrière un
    CDN partage ses IP avec d'autres sites, qui deviennent joignables par IP pendant ce TTL (pas de contrôle du
    SNI) ; le filtrage ne s'applique qu'aux **pods** : nodes, pods `hostNetwork` et pods privilégiés sortent sans
    filtre par la NAT Gateway, avec l'IP que les PSP mettent en liste blanche. La seule protection aujourd'hui est
    le label PSA `restricted` du namespace (prérequis manuel, ci-dessus). En prod, la cible est Azure Firewall
    dans le hub (exigence PCI-DSS 1.3.2 / 1.4, voir l'ADR-0006).
