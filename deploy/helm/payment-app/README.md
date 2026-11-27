# Chart Helm `payment-app`

Déploie **l'appli seule** : Deployment (sans `replicas`, piloté par le HPA), Service, HPA, PDB, ServiceAccount,
ConfigMap, NetworkPolicy et, sur Azure, `SecretStore` + `ExternalSecret` (Key Vault → Secret `payment-secrets`).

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
`payment` : Secret depuis `.env`, section Postgres de `k8s-local.yml` avec `namespace: payment-helm`, puis
`helm upgrade --install payment-app deploy/helm/payment-app -n payment-helm --set service.type=ClusterIP --wait`
(ClusterIP : le LoadBalancer de `payment` occupe déjà le port 8080) et `kubectl port-forward svc/payment-app 18080:8080`.

| Vérification | Résultat |
|---|---|
| 3 pods `Ready`, répartis sur les nodes ; HPA (métriques OK) et PDB actifs | OK |
| Parcours du README : autorisation `ECOMMERCE`, rejeu de la même `Idempotency-Key`, capture, remboursement partiel | `AUTHORIZED` → 200 → `CAPTURED` → remboursé 1000 |
| Isolation : autre marchand sur ce paiement / clé `ECOMMERCE` sur l'API marchand | 404 / 403 |
| NetworkPolicy : Postgres depuis un pod d'un autre namespace | bloqué |
| Logs de l'appli : aucune donnée du payload consommateur | OK |
| `helm upgrade --reuse-values` (rollout) | OK |

Non testé en local : le mode Job des migrations et External Secrets (exigent Workload Identity, donc Azure).
Nettoyage : `helm uninstall payment-app -n payment-helm` puis `kubectl delete namespace payment-helm`.

## Sur Azure

`values-azure-dev.yaml` (et `values-azure-prod.yaml` en plus pour la prod) : chaque valeur vient d'un output
Terraform. Prérequis : External Secrets Operator dans le cluster, et
`kubectl apply -f deploy/k8s/addons/azure-monitor-agentconfig.yml` (pas de collecte des variables
d'environnement par Container Insights).

## Migrations Flyway

Deux modes, exclusifs (le chart refuse les deux à la fois) :

- `secrets.flywayUser.enabled` (dev par défaut) : Flyway tourne dans le pod de l'appli avec le rôle
  `payment_migrator`. Simple, mais les identifiants DDL sont dans chaque pod.
- `migrations.job.enabled` (cible, **désactivé, non vérifié**) : Job hook Helm (`pre-install,pre-upgrade`) avec son
  ServiceAccount (sans Workload Identity) et son Secret `payment-migrator-secrets` ; ServiceAccount, SecretStore,
  ExternalSecret et NetworkPolicy des migrations sont eux aussi des hooks, créés avant le Job ; l'appli démarre avec
  `SPRING_FLYWAY_ENABLED=false` et ne voit jamais ces identifiants. Le Job lance l'image en mode non web : il reste
  à vérifier, côté appli, que le contexte démarre sans les secrets métier et s'arrête après la migration.

Fonctionnement du mode Job : le Job **et tout ce dont il dépend** (ServiceAccount sans Workload Identity,
ServiceAccount + `SecretStore` dédiés à External Secrets, `ExternalSecret` du migrateur, NetworkPolicy) sont des
hooks `pre-install,pre-upgrade` : ils sont créés avant les ressources de la release, au premier install comme au
passage du mode 1 au mode 2. Le Job lit `config.dbUrl` et le profil dans les values de la release en cours (pas
dans la ConfigMap de l'appli, encore celle de la release précédente en pre-upgrade).

Limites connues du mode Job :
- **Non vérifié côté appli** : arrêt du processus après la migration en mode non web (voir plus haut).
- **`--timeout`** : Helm attend la fin du Job ; le prendre supérieur à `migrations.job.activeDeadlineSeconds`
  (900 s par défaut, synchronisation d'External Secrets comprise), ex. `--timeout 20m`.
- **Nettoyage** : ExternalSecret (et son Secret), SecretStore et ServiceAccount d'External Secrets des migrations
  sont supprimés après un passage réussi (`hook-succeeded`, à confirmer sur un vrai cluster). **Après un échec**
  seulement, ils restent (`helm uninstall` ne suit pas les hooks) : supprimer à la main les objets de label
  `app.kubernetes.io/component=migrations`.
- Terraform crée l'identité fédérée `payment-migrations-eso` nécessaire au `SecretStore` des migrations.

## Garde-fous du rendu

- `image.requireDigest: true` (prod) : refus sans `image.digest` au format `sha256:<64 hex>`. Rendre les values de
  prod demande donc `--set image.digest=sha256:...`.
- `config.allowLocalProfile: false` (prod) : refus d'un profil Spring contenant `local`.

## Points de sécurité

- **Namespace** : le chart ne le crée pas. Il doit porter le label Pod Security Admission
  `pod-security.kubernetes.io/enforce: restricted` (le Deployment le respecte : non-root, seccomp, pas de
  capabilities, rootfs en lecture seule).
- **Images** : en prod, déployer par `image.digest`. Au backlog : signature des images (Notation) et
  vérification à l'admission (Ratify + Azure Policy).
- **NetworkPolicy** : entrée 8080 depuis l'ingress controller, sortie DNS, Postgres et HTTPS Internet. À
  resserrer en prod sur les FQDN des PSP (Cilium `toFQDNs` ou Azure Firewall).
