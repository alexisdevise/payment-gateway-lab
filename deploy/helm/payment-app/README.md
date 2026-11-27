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

## Sur Azure

`values-azure-dev.yaml` (et `values-azure-prod.yaml` en plus pour la prod) : chaque valeur vient d'un output
Terraform. Prérequis : External Secrets Operator dans le cluster, et
`kubectl apply -f deploy/k8s/addons/azure-monitor-agentconfig.yml` (pas de collecte des variables
d'environnement par Container Insights).

## Migrations Flyway

Deux modes, exclusifs (le chart refuse les deux à la fois) :

- `secrets.flywayUser.enabled` (dev par défaut) : Flyway tourne dans le pod de l'appli avec le rôle
  `payment_migrator`. Simple, mais les identifiants DDL sont dans chaque pod.
- `migrations.job.enabled` (cible, **désactivé, non vérifié**) : Job hook Helm (`post-install,pre-upgrade`) avec son
  ServiceAccount (sans Workload Identity) et son Secret `payment-migrator-secrets` ; l'appli démarre avec
  `SPRING_FLYWAY_ENABLED=false` et ne voit jamais ces identifiants. Le Job lance l'image en mode non web : il reste
  à vérifier, côté appli, que le contexte démarre sans les secrets métier et s'arrête après la migration.

Limites connues du mode Job :
- **Passage du mode 1 au mode 2** : le Job est un hook `pre-upgrade`, mais son ServiceAccount, son ExternalSecret et
  sa NetworkPolicy sont des objets ordinaires, créés *après* les hooks pre-upgrade. Activer le Job sur une release
  existante bloque l'upgrade jusqu'au `--timeout`. Correctif prévu : faire de ces trois objets des hooks
  `pre-install,pre-upgrade` (poids -10) et passer le Job en `pre-install,pre-upgrade`.
- **Pas de `--wait` / `--atomic` au premier install** : Helm attend que les pods soient prêts avant les hooks
  post-install, or l'appli (`ddl-auto: validate`) ne devient pas prête sans schéma.
- En pre-upgrade, le Job lit la ConfigMap de la release **précédente** : changer `config.dbUrl` et migrer dans la
  même release migre l'ancienne base.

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
