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
│                        │ token Entra de id-payment-dev-frc-app            │
│                        ├──────────► Key Vault (PE) ──► External Secrets   │
│                        │                               → Secret K8s       │
│ snet-postgres /24 ◄────┘ PostgreSQL Flexible 16 (délégué, sans IP publique)│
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
| `envs/dev/` | Assemble les modules : un dossier et un state par environnement |

## Lancer

Prérequis : Terraform >= 1.11, Azure CLI, `az login`, puis `$env:ARM_SUBSCRIPTION_ID = "<id>"`.

```powershell
terraform -chdir=bootstrap init
terraform -chdir=bootstrap apply
terraform -chdir=bootstrap output backend_config   # à recopier dans envs/dev/backend.hcl

cd envs/dev
terraform init -backend-config=backend.hcl
terraform plan -var-file=dev.tfvars -out=dev.tfplan
terraform apply dev.tfplan
```

Sans souscription : `terraform init -backend=false` puis `terraform validate` vérifie le code sans rien créer.

## Choix et points d'attention

- **Aucun secret dans le state.** Le mot de passe Postgres est une ressource `ephemeral` passée à des attributs
  write-only (`administrator_password_wo`, `value_wo`). Rotation : incrémenter `postgres_password_version`.
  La clé AES et les hash des clés API sont mis dans Key Vault hors Terraform.
- **Secrets dans le cluster.** External Secrets Operator lit Key Vault avec l'identité workload et crée le Secret
  `payment-secrets` (même nom qu'avec kind) : les manifests de l'appli ne changent pas.
- **Cible passwordless.** Postgres accepte déjà l'auth Entra. Il reste à créer le rôle de l'identité dans Postgres
  (`pgaadauth_create_principal`) et à ajouter `azure-identity-extensions` côté JDBC : le mot de passe disparaît.
- **Egress par NAT Gateway** (`outbound_type = userAssignedNATGateway`) : IP fixe pour les PSP, pas d'épuisement SNAT.
- **Dépendances implicites.** Les outputs `subnet_ids` et `private_dns_zone_ids` du module réseau portent un
  `depends_on` : AKS n'est créé qu'après l'association NAT, Postgres qu'après le lien DNS.
- **Garde-fous** : `prevent_destroy` sur la base et le state, `ignore_changes` sur la zone Postgres (bascule HA)
  et le nombre de nodes (autoscaler), purge protection sur Key Vault.
- **Accès Key Vault depuis la CI.** Tant que les runners sont hors du VNet, le coffre garde un accès public filtré
  par IP (`deployer_ip_ranges`). Avec des runners dans le VNet : accès public coupé.
- **Terraform face à Helm.** Terraform pose le socle (change rarement), Helm/GitOps déploie l'appli (à chaque
  release). Les outputs d'`envs/dev` (ACR, URL JDBC, URI Key Vault, client id) alimentent les values du chart.

## Pour aller plus loin (hors lab, pour des raisons de coût)

Front Door ou Application Gateway avec WAF en entrée, Azure Firewall et hub (topologie hub & spoke de la landing
zone), Managed Prometheus et Grafana, Azure Policy (refus des IP publiques, tags obligatoires), Defender for
Containers. Côté CI : `fmt -check`, `validate`, `tflint` et `checkov` sur la PR, plan commenté, apply au merge,
authentification par OIDC (identité fédérée GitHub, sans secret client).
