# Terraform – infra Azure de payment-gateway-lab

Seule l'appli tourne dans Kubernetes (AKS, stateless). Tout ce qui a un état est un service managé hors du cluster.

```
                 PSP A / PSP B  ◄── IP sortante fixe (whitelist PSP)
                        ▲
                  NAT Gateway
                        │
┌──────────────── vnet-payment-dev-frc (10.20.0.0/16) ─────────────────────┐
│ snet-aks /22      AKS : pool system (add-ons) + pool apps (payment-app)  │
│                   CNI Overlay + Cilium, Workload Identity, Entra RBAC    │
│     ESO : token Entra de id-payment-dev-frc-eso ──► Key Vault (PE)       │
│     appli : token Entra de id-payment-dev-frc-app (aucun rôle Key Vault) │
│                        │ (login.microsoftonline.com, 443)                 │
│ snet-postgres /24 ◄────┘ PostgreSQL Flexible 16 : auth Entra (appli),     │
│                          mot de passe (migrateur, pgadmin)                │
│ snet-pe /24       Private Endpoints : Key Vault, ACR (Premium)            │
└──────────────────────────────────────────────────────────────────────────┘
  ACR (AcrPull pour le kubelet)      Log Analytics (Container Insights)
```

## Arborescence

| Dossier | Rôle |
|---|---|
| `bootstrap/` | Compte de stockage du state (state local, une fois par souscription) |
| `modules/network` | VNet, sous-réseaux (`for_each`, délégation), NAT Gateway, zones DNS privées |
| `modules/aks` | Cluster, identité du plan de contrôle, pool `apps` |
| `modules/acr` | Registre, `AcrPull`, Private Endpoint optionnel |
| `modules/keyvault` | Coffre RBAC, rôles, Private Endpoint |
| `modules/postgres` | Flexible Server privé, base `payment_db`, admins Entra |
| `stacks/payment` | Assemble les modules pour un environnement (écrit une seule fois) |
| `envs/dev/`, `envs/prod/` | Valeurs de l'environnement, backend (un state par env), provider |
| `*/tests/*.tftest.hcl` | Tests `terraform test` hors ligne (`mock_provider`, sans Azure) |

## Lancer

Prérequis : Terraform >= 1.11, Azure CLI, `az login`, puis `$env:ARM_SUBSCRIPTION_ID = "<id>"`.

```powershell
terraform -chdir=bootstrap init
terraform -chdir=bootstrap apply
terraform -chdir=bootstrap output backend_config   # à recopier dans envs/<env>/backend.hcl (tfstate-dev / tfstate-prod)

cd envs/dev
terraform init -backend-config=backend.hcl
terraform plan -var="key_vault_secrets_officer_principal_id=<object id>" `
  -var='aks_api_server_authorized_ip_ranges=["<ton ip>/32"]' -out=dev.tfplan
terraform apply dev.tfplan
```

Sans souscription, rien n'est créé :

```powershell
terraform -chdir=stacks/payment init
terraform -chdir=stacks/payment test     # idem dans modules/acr, modules/aks, modules/network, modules/postgres
terraform -chdir=envs/prod init -backend=false
terraform -chdir=envs/prod test          # les valeurs de prod passent toutes les validations
```

La CI ([.github/workflows/terraform.yml](../../.github/workflows/terraform.yml)) :

- **PR** : fmt, validate, tests, tflint, checkov ([.checkov.yaml](.checkov.yaml), exceptions justifiées), puis
  plan **dev uniquement** avec l'identité dev-pr (`-lock=false -refresh=false` : sans accès aux secrets, le plan
  ne voit pas une dérive hors Terraform ; elle apparaît au plan de main). Le commentaire de PR est posté par
  un job séparé qui ne lance pas Terraform (seul job avec `pull-requests: write`).
- **main** : `plan-dev` → `apply-dev`, puis `plan-prod` → `apply-prod`. Chaque plan est enregistré, publié dans
  le résumé du run, et **c'est ce plan-là** qui est appliqué : le relecteur de l'environnement `prod` approuve en
  connaissant le plan. Les jobs prod tournent sur des runners self-hosted du VNet (`vars.PROD_RUNNER_LABEL`).
- **Runners prod** : **éphémères (JIT)**, détruits après un job, dans un **groupe de runners** limité à ce dépôt et
  au workflow `.github/workflows/terraform.yml@refs/heads/main`. Chaque job prod commence par une garde (push sur
  main uniquement) et finit par un nettoyage (`tfplan`, `.terraform`, `~/.azure`). **Sur un dépôt personnel**
  (pas de groupes de runners), les jobs prod ne doivent **pas** utiliser de runner self-hosted : un workflow de PR
  pourrait le cibler et réutiliser ce qu'il a laissé.

## Identités CI (OIDC, une identité fédérée par usage)

| Identité | Sujet OIDC | Rôles Azure |
|---|---|---|
| **dev-pr** | `pull_request` | Reader sur le RG dev, Storage Blob Data Reader sur `tfstate-dev`. **Aucun** rôle Key Vault ni AKS (du code de PR ne lit aucun secret) |
| **dev-plan** | `environment:dev-plan` (main) | Reader sur le RG dev, Azure Kubernetes Service Cluster User Role sur AKS dev, Key Vault Secrets User sur les deux coffres dev, Storage Blob Data Reader sur `tfstate-dev` |
| **prod-plan** | `environment:prod-plan` | Les mêmes, sur les ressources prod et `tfstate-prod` |
| **dev apply** | `environment:dev` | Contributor sur le RG dev ; Role Based Access Control Administrator avec **condition ABAC** limitée aux rôles AcrPull, Key Vault Secrets User, Key Vault Secrets Officer, Network Contributor, Azure Kubernetes Service Cluster User Role, Azure Kubernetes Service RBAC Admin et Azure Kubernetes Service RBAC Cluster Admin (et, pour ces trois derniers, aux seuls principaux `aks_cluster_admin_group_object_id` / `aks_namespace_deployer_principal_id`) ; Storage Blob Data Contributor sur `tfstate-dev` |
| **prod apply** | `environment:prod` (relecteurs obligatoires) | Les mêmes, sur prod et `tfstate-prod` |

**Risque résiduel accepté** : rafraîchir un secret géré par Terraform exige de pouvoir le lire. Les identités
dev-plan et prod-plan lisent donc `PG-ADMIN-PASSWORD`, et prod-plan tourne sur chaque push sur `main`, **avant**
l'approbation prod : du code fusionné sur `main` peut le lire. Parades : relecteurs aussi sur `prod-plan`, ou sortir
ce secret de Terraform (auth Entra seule sur Postgres).

- L'identité d'apply est aussi `key_vault_secrets_officer_principal_id` (une seule variable GitHub par
  environnement, `DEV_KV_OFFICER_PRINCIPAL_ID` / `PROD_KV_OFFICER_PRINCIPAL_ID`) : c'est elle qui écrit
  `PG-ADMIN-PASSWORD` dans le coffre admin `kv-<env>-adm`, sur lequel ni ESO ni l'appli n'ont **aucun** rôle.
- `postgres_entra_admin_group` (variables GitHub `DEV_PG_ENTRA_ADMIN_GROUP` / `PROD_PG_ENTRA_ADMIN_GROUP`, JSON
  `{"display_name": "...", "object_id": "..."}`, pas un secret) : le groupe administrateur Entra de Postgres.
- Accès à l'API Kubernetes (Azure RBAC pour Kubernetes, pas de compte local) : **deux principaux seulement**.
  `aks_cluster_admin_group_object_id` (variables `DEV_AKS_ADMIN_GROUP_OBJECT_ID` / `PROD_AKS_ADMIN_GROUP_OBJECT_ID`) :
  groupe plateforme, « RBAC Cluster Admin » ; il applique [deploy/k8s/policies](../k8s/policies/eso-serviceaccounts-vap.yml)
  et installe ESO. `aks_namespace_deployer_principal_id` (`DEV_AKS_DEPLOYER_PRINCIPAL_ID` /
  `PROD_AKS_DEPLOYER_PRINCIPAL_ID`) : identité CI qui fait le `helm upgrade`, « RBAC Admin » sur le **seul**
  namespace `payment` (portée `<id AKS>/namespaces/payment`), aucun droit sur les objets cluster. Les deux doivent
  être distincts (validation). Sans la condition ABAC sur les principaux, l'identité d'apply pourrait s'attribuer
  « RBAC Cluster Admin » : à configurer avec elle.
- La stack crée son resource group : avec « Contributor sur le RG », le RG doit être créé avant (équipe
  plateforme) et importé (`import {}`), sinon Contributor sur une souscription dédiée à l'environnement.
- Les droits sur les conteneurs du state se déclarent dans le bootstrap (`state_writers`, `state_readers`).
- Aucune identité prod n'est utilisable depuis une PR.

## Environnements GitHub à configurer

À créer dans Settings > Environments, ou par code avec [deploy/github](../github/main.tf) (provider
`integrations/github`, validé hors ligne, jamais appliqué) :

| Environnement | Branche de déploiement | Relecteurs | Identité (variables `AZURE_CLIENT_ID`, `AZURE_SUBSCRIPTION_ID`) |
|---|---|---|---|
| `dev-plan` | `main` uniquement | non | dev-plan |
| `dev` | `main` uniquement | non | dev apply |
| `prod-plan` | `main` uniquement | non | prod-plan |
| `prod` | `main` uniquement | **oui**, sans auto-approbation | prod apply |

Aucun secret GitHub, ni au niveau dépôt ni au niveau environnement : tout est OIDC. Ces protections ne valent que si
elles sont réellement configurées ; les commentaires du workflow ne protègent rien.

## Rôles Postgres (une fois par environnement, hors Terraform)

Terraform crée l'admin local du serveur (`pgadmin`, mot de passe sous `PG-ADMIN-PASSWORD` dans le coffre
**admin** `kv-<env>-adm`, distinct du coffre lu par ESO) et l'**administrateur Entra** : le groupe
`postgres_entra_admin_group` (équipe DBA / plateforme). L'appli et Flyway utilisent deux rôles de moindre privilège
([sql/001-app-roles.sql](sql/001-app-roles.sql)), et l'appli s'y connecte **sans mot de passe**
([sql/002-app-entra-principal.sql](sql/002-app-entra-principal.sql)) :

1. Depuis le VNet (runner self-hosted : `runner_cidrs` ouvre aussi 5432 vers `snet-postgres` ; en dev,
   `az aks command invoke`), connecté **sous le nom du groupe admin Entra** avec son propre token
   (`az account get-access-token --resource-type oss-rdbms`, dans `PGPASSWORD` le temps de la session) :
   `psql "host=<fqdn> dbname=payment_db user=<groupe> sslmode=verify-full sslrootcert=<bundle CA>" -v passwordless=1 -f sql/001-app-roles.sql`
   (TLS vérifié : le token est envoyé comme mot de passe ; bundle des CA Azure, celui de la ConfigMap `postgres-ca`).
   Seul le mot de passe de `payment_migrator` est demandé (`\prompt`, jamais en ligne de commande) ; `payment_app` est
   créé `NOLOGIN`. Le groupe doit être **propriétaire** de `payment_db` (ou membre du rôle propriétaire) : sinon le
   `REVOKE` sur la base n'est qu'un WARNING, et 001 s'arrête en erreur. Le même groupe exécute 001 et 002 : sous
   PostgreSQL 16, accorder un rôle exige l'option ADMIN, que seul son créateur reçoit.
2. Ranger dans Key Vault : `DB-MIGRATOR-USER` = `payment_migrator`, `DB-MIGRATOR-PASSWORD` (`az keyvault secret set`).
   **Plus de `DB-USER` / `DB-PASSWORD`** (supprimer ceux d'un environnement existant après l'étape 3). Autres
   secrets de l'appli : une entrée `PAYMENT-CRYPTO-KEY-<keyId>` par clé AES (ex. `PAYMENT-CRYPTO-KEY-dev-2026-11`,
   fichier `payment.crypto.keys.dev-2026-11` dans le pod) et `API-KEY-SHA256-<CONSOMMATEUR>`.
3. Juste après l'apply, sur la base `postgres` (même `sslmode=verify-full`) :
   `psql ... dbname=postgres ... -v principal_name=<output app_identity_name> -v principal_oid=<output app_identity_principal_id> -f sql/002-app-entra-principal.sql`
   (`pgaadauth_create_principal_with_oid` : rôle lié à l'object id de l'identité, sauté s'il existe déjà ;
   `GRANT payment_app TO ...`). Rejouable.
4. Puis `helm upgrade` (`postgres.auth: entra`) : DB_USER = `app_identity_name`, token Entra en guise de mot de
   passe ; l'ExternalSecret ne lit plus que `payment_migrator` (Job Flyway) et les secrets de l'appli.
5. Environnement qui passe du mot de passe à Entra ID seulement (001 exécuté sans `passwordless`) : **une fois le
   rollout terminé**, rejouer 002 avec `-v disable_app_password=1` (`payment_app` devient `NOLOGIN` sans mot de
   passe), puis supprimer `DB-USER` / `DB-PASSWORD` de Key Vault. Avant le rollout, les pods encore en mode password
   perdraient la base.

L'historique Flyway est retiré à `payment_app` par le callback `afterMigrate` de l'appli
(`src/main/resources/db/callback/afterMigrate.sql`, exécuté par le migrateur, propriétaire de la table, à chaque
migration, Job migrate-only compris) : l'ordre 001 / premier déploiement ne compte plus ; les blocs de 001 et 002
restent en secours.

**Administrateurs Entra et groupes imbriqués** : les postconditions « une identité workload n'est pas
administrateur » comparent les object id passés à Terraform ; elles ne voient pas une identité **membre** du
groupe admin (directement ou par un groupe imbriqué). Au backlog : groupe role-assignable (seuls les
administrateurs de rôles privilégiés en gèrent les membres), adhésion par PIM (just-in-time) et revues d'accès.

Choix du rôle : le principal Entra est **membre** de `payment_app` (`WITH INHERIT TRUE, SET FALSE`) au lieu de
recevoir des droits recopiés. `payment_app` reste l'unique définition des droits DML : les droits par défaut de
001 (`ALTER DEFAULT PRIVILEGES FOR ROLE payment_migrator ... TO payment_app`) valent pour les tables que Flyway créera
ensuite, et l'historique Flyway reste hors de portée (vérifié sur un Postgres 16 local, `pgaadauth` simulé).

`db_passwordless = false` (non utilisé par les envs) : pas d'identité de l'appli, retour à `DB-USER` / `DB-PASSWORD`.

## Choix et points d'attention

- **Secrets et state.** Le mot de passe admin Postgres est une ressource `ephemeral` passée à des attributs
  write-only (`administrator_password_wo`, `value_wo`) : il n'est ni dans le state ni dans le plan. Rotation :
  incrémenter `postgres_password_version`. La clé AES et les hash des clés API sont mis dans Key Vault hors
  Terraform. Log Analytics sans clé partagée (`local_authentication_enabled = false`). Ce qui reste : le state
  contient les autres attributs des ressources (id, FQDN...), et l'artefact `tfplan` de la CI embarque une copie
  du state précédent (artefact privé au run, rétention 1 jour, supprimé du runner en fin de job).
- **Secrets dans le cluster.** External Secrets Operator lit Key Vault avec **son** identité (`id-<env>-eso`,
  « Key Vault Secrets User », fédérée avec les ServiceAccounts `payment-eso` et `payment-migrations-eso`, sur
  lesquels aucun pod ne tourne) et crée le Secret `payment-secrets` (même nom qu'avec kind). « Aucun pod ne tourne »
  est imposé à l'admission par [eso-serviceaccounts-vap.yml](../k8s/policies/eso-serviceaccounts-vap.yml)
  (ValidatingAdmissionPolicy, appliquée par le groupe plateforme) : pod, TokenRequest (sauf par le contrôleur ESO)
  et Secret de token longue durée refusés pour ces ServiceAccounts dans `payment`. Créer un ExternalSecret reste une
  lecture du coffre : seul le déployeur CI le peut (RBAC du namespace).
- **Postgres sans mot de passe pour l'appli** (`db_passwordless`, défaut `true`). Identité dédiée `id-<env>-app`
  (nom = rôle Postgres = DB_USER du chart), fédérée avec `system:serviceaccount:payment:payment-app` et l'OIDC
  issuer d'AKS, **sans aucun rôle Key Vault** : un pod de l'appli compromis obtient un token Postgres (droits DML de
  `payment_app`), pas les secrets du coffre. Les deux identités sont refusées comme administrateur Entra
  (postconditions), et `db_passwordless` exige au moins un administrateur Entra (validation). Outputs :
  `app_identity_client_id`, `app_identity_name`, `app_identity_principal_id`, `eso_identity_client_id` (aucun
  secret ; `workload_identity_client_id` n'existe plus).
- **Résiduel : l'auth par mot de passe reste active** sur le serveur (`password_auth_enabled = true`) : le migrateur
  (`payment_migrator`, Job Flyway, `DB-MIGRATOR-PASSWORD`) et `pgadmin` (bootstrap, secours si Entra ID est
  indisponible) en ont encore besoin. Au backlog : migrateur en Entra ID (identité dédiée au Job), puis
  `password_auth_enabled = false`, ce qui sortirait aussi `PG-ADMIN-PASSWORD` du state et de la CI.
- **Egress par NAT Gateway** (`outbound_type = userAssignedNATGateway`) : IP fixe pour les PSP, pas d'épuisement SNAT.
- **Egress filtré par FQDN** (`aks_fqdn_filtering_enabled`, activé en dev et en prod) : Advanced Container
  Networking Services, volet sécurité (`network_profile.advanced_networking.security_enabled`, azurerm 4.81 du lock
  file). Il permet les CiliumNetworkPolicy `toFQDNs` du chart : HTTPS sortant vers les seuls noms des PSP au lieu
  de tout Internet. Exige le dataplane Cilium (imposé par l'API AKS ; la `precondition` du module n'est qu'un fil
  d'alarme pour un futur refactor, elle ne peut pas échouer aujourd'hui). azurerm `~> 4.45` (première version avec
  `advanced_networking`). **Payant** : ACNS est facturé par
  node et par heure, en plus du cluster (voir la grille tarifaire AKS) ; l'observabilité ACNS (Hubble) n'est pas
  activée. Sans ACNS, AKS ne prend pas en charge les règles FQDN (comportement exact non vérifié, pas de cluster) :
  le désactiver pour économiser impose aussi `networkPolicy.egress.fqdn.enabled: false` dans le chart, ce qui
  rouvre 443 vers Internet.
- **Egress des nodes non filtré.** Les CiliumNetworkPolicy ne s'appliquent qu'aux pods : les nodes, les pods
  `hostNetwork` et privilégiés sortent librement par la NAT Gateway, dont l'IP est celle que les PSP autorisent.
  Mitigation actuelle : namespace en PSA `restricted` (prérequis manuel). Cible prod (PCI-DSS 1.3.2 / 1.4) : Azure
  Firewall dans le hub, `outbound_type = userDefinedRouting` (UDR vers le firewall à la place de la NAT Gateway),
  avec une liste blanche limitée aux FQDN exigés par AKS et à ceux des PSP. Non fait (coût, hub hors lab).
- **Dépendances implicites.** Les outputs `subnet_ids` et `private_dns_zone_ids` du module réseau portent un
  `depends_on` : AKS n'est créé qu'après l'association NAT, Postgres qu'après le lien DNS.
- **Garde-fous** : `prevent_destroy` sur la base et le state, `ignore_changes` sur la zone Postgres (bascule HA)
  et le nombre de nodes (autoscaler), purge protection sur Key Vault.
- **Accès Key Vault depuis la CI.** Dev : accès public avec `default_action = "Allow"`, la garde est Entra ID +
  RBAC (les runners GitHub hébergés ont des IP changeantes, un filtre IP les bloquerait). Prod : accès public
  coupé, `Deny`, runners self-hosted passant par le Private Endpoint. `time_sleep` de 90 s après l'attribution
  des rôles : la propagation RBAC sur le plan de données n'est pas immédiate.
- **Journaux d'audit** vers Log Analytics : Key Vault (AuditEvent), AKS (kube-audit-admin, guard), Postgres
  (PostgreSQLLogs, avec log_connections / log_disconnections), ACR (connexions, push/pull). Prod : 365 jours de
  rétention totale (table AzureDiagnostics), dont 90 consultables.
- **Secrets et Container Insights.** L'agent collecte par défaut les variables d'environnement des conteneurs :
  coupé par `deploy/k8s/addons/azure-monitor-agentconfig.yml` et `AZMON_COLLECT_ENV=false` dans le chart.
  Correctif cible côté appli (suivi, non fait) : secrets montés en fichiers et lus par Spring `configtree:`.
- **Filtrage réseau** : NSG sur `snet-postgres` (5432 depuis `snet-aks` seulement) et `snet-pe` (443 depuis
  `snet-aks` et les runners), refus explicite ensuite ; NetworkPolicy du chart en entrée et en sortie.
- **Tests sans Azure.** `mock_provider` simule azurerm : on teste le nommage, l'adressage, les validations
  croisées (HA interdite en burstable, Private Endpoint ACR seulement en Premium). Le test prod évalue le vrai module AKS
  (`override_resource`) et vérifie l'output `posture` (SKU, cluster privé, filtrage FQDN, HA, rétention, auth
  Postgres, rôles Key Vault). La stack vérifie les identités séparées (sujets fédérés, aucun rôle Key Vault pour
  l'appli) et refuse une identité workload comme administrateur Entra.
- **Terraform face à Helm.** Terraform pose le socle (change rarement), Helm/GitOps déploie l'appli (à chaque
  release). Les outputs d'`envs/<env>` (ACR, URL JDBC, URI Key Vault, client id) alimentent les values du chart
  [deploy/helm/payment-app](../helm/payment-app/values-azure-dev.yaml).

- **Refactor sans `moved`.** dev n'a jamais été appliqué : le passage à `stacks/payment` n'a pas besoin de blocs
  `moved`, pas plus que la séparation des identités (`azurerm_user_assigned_identity.payment_app` devient
  l'identité de l'appli, `.eso` celle d'External Secrets ; un changement de nom recrée l'identité de toute façon). Si un state existait d'avant ce refactor, il faudrait des `moved { from = azurerm_x.y, to = module.payment.azurerm_x.y }`.
- **Ingress** : add-on AKS application routing (`web_app_routing`, NGINX managé dans `app-routing-system`),
  référencé par la NetworkPolicy du chart.

## Pour aller plus loin (hors lab, pour des raisons de coût)

Front Door ou Application Gateway avec WAF en entrée, Azure Firewall et hub (topologie hub & spoke de la landing
zone), Managed Prometheus et Grafana, Azure Policy (refus des IP publiques, tags obligatoires), Defender for
Containers, signature des images (Notation + Ratify).
