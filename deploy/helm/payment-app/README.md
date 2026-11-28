# Chart Helm `payment-app`

Déploie **l'appli seule** : Deployment (sans `replicas`, piloté par le HPA), Service, HPA, PDB, ServiceAccount,
ConfigMap, NetworkPolicy et, sur Azure, `SecretStore` + `ExternalSecret` (Key Vault → Secret `payment-secrets`).

- **Secrets en fichiers, jamais en variables d'environnement** : le Secret est monté en lecture seule sous
  `/run/secrets/payment` (mode `0440`, groupe `fsGroup` 10001) et lu par Spring
  (`SPRING_CONFIG_IMPORT=optional:configtree:/run/secrets/payment/`, nom du fichier = nom de la propriété).
  `secrets.files` renomme les clés du Secret local (`POSTGRES_USER` → `DB_USER`...) ; sur Azure, les clés produites
  par l'ExternalSecret sont déjà les noms de fichiers (`DB_USER`, `payment.crypto.keys.<keyId>`, `API_KEY_SHA256_*`).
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
Terraform. Prérequis : External Secrets Operator dans le cluster, et
`kubectl apply -f deploy/k8s/addons/azure-monitor-agentconfig.yml` (pas de collecte des variables
d'environnement par Container Insights).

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

- `image.requireDigest: true` (prod) : refus sans `image.digest` au format `sha256:<64 hex>`. Rendre les values de
  prod demande donc `--set image.digest=sha256:...`.
- `config.allowLocalProfile: false` (prod) : refus d'un profil Spring contenant `local`.
- `postgres.tls.required: true` (prod) : refus sans `postgres.tls.caConfigMap` (TLS vérifié obligatoire) ; rendre les
  values de prod demande donc aussi `--set postgres.tls.caConfigMap=<ConfigMap>`. L'URL ajoute
  `channelBinding=require` (`postgres.tls.channelBinding`, pgjdbc 42.7.4).
- Avec `image.requireDigest` (prod) : refus de toute valeur restée `<...>` (outputs Terraform non reportés).
- `secrets.flywayUser.enabled` exige `secrets.externalSecrets.enabled` ; exclusif avec `migrations.job.enabled`.
- `consumers[].apiKeyFile` doit être de la forme `API_KEY_SHA256_<NOM>` (un nom de fichier, jamais une valeur).

## Points de sécurité

- **Namespace** : le chart ne le crée pas. Il doit porter le label Pod Security Admission
  `pod-security.kubernetes.io/enforce: restricted` (le Deployment le respecte : non-root, seccomp, pas de
  capabilities, rootfs en lecture seule).
- **Images** : en prod, déployer par `image.digest`. Au backlog : signature des images (Notation) et
  vérification à l'admission (Ratify + Azure Policy).
- **NetworkPolicy** : entrée 8080 depuis l'ingress controller, sortie DNS, Postgres et HTTPS Internet. À
  resserrer en prod sur les FQDN des PSP (Cilium `toFQDNs` ou Azure Firewall).
