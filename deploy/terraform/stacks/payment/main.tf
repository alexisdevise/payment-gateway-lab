# Stack "payment" : assemble les modules pour UN environnement. Elle est appelée par envs/dev et envs/prod, qui ne
# portent que leurs valeurs, leur backend (un state par env) et leur provider : le code de l'assemblage n'existe
# qu'une fois. On préfère un dossier par env aux workspaces Terraform : un dossier se relit et s'isole mieux en CI.

data "azurerm_client_config" "current" {}

locals {
  # Convention de nommage CAF : <type>-<workload>-<env>-<région>, ex. aks-payment-dev-frc.
  name    = "${var.workload}-${var.environment}-${var.location_short}"
  name_az = replace(local.name, "-", "") # pour les ressources sans tiret autorisé (ACR)

  tags = merge(var.tags, {
    workload    = var.workload
    environment = var.environment
    managed_by  = "terraform"
  })

  # Identités dans Kubernetes : namespace et ServiceAccounts du chart deploy/helm/payment-app.
  k8s_namespace           = "payment"
  k8s_service_account     = "payment-app" # pods de l'appli (serviceAccount.name)
  k8s_eso_service_account = "payment-eso" # SecretStore de l'appli (secrets.externalSecrets.serviceAccountName)

  # Plan d'adressage, calculé (cidrsubnet(base, bits ajoutés, index)) plutôt que recopié à la main.
  cidr_aks      = cidrsubnet(var.vnet_cidr, 6, 0) # /22 : nodes seulement (pods en overlay)
  cidr_postgres = cidrsubnet(var.vnet_cidr, 8, 4) # /24
  cidr_pe       = cidrsubnet(var.vnet_cidr, 8, 5) # /24 : Private Endpoints
}

resource "azurerm_resource_group" "this" {
  name     = "rg-${local.name}"
  location = var.location
  tags     = local.tags
}

# --- Journaux ---------------------------------------------------------------------------------------------------

resource "azurerm_log_analytics_workspace" "this" {
  name                = "log-${local.name}"
  resource_group_name = azurerm_resource_group.this.name
  location            = azurerm_resource_group.this.location
  sku                 = "PerGB2018"
  retention_in_days   = var.log_retention_days # rétention « interactive » (requêtable), la plus chère
  # Pas de clé partagée (primary_shared_key) : ingestion et requêtes en Entra ID uniquement (agents AKS en MSI).
  local_authentication_enabled = false
  tags                         = local.tags
}

# Journaux d'audit (Key Vault, AKS, Postgres, ACR) dans AzureDiagnostics, logs de l'appli (stdout JSON ECS) dans
# ContainerLogV2 (Container Insights, via la DCR de modules/aks). Rétention totale plus longue que la rétention
# interactive : au-delà, les données sont archivées (restaurables, peu coûteuses).
# ContainerLogV2 n'existe dans le workspace qu'une fois Container Insights activé : le cluster passe avant.
resource "azurerm_log_analytics_workspace_table" "audit" {
  for_each = toset(["AzureDiagnostics", "ContainerLogV2"])

  name                    = each.key
  workspace_id            = azurerm_log_analytics_workspace.this.id
  retention_in_days       = var.log_retention_days
  total_retention_in_days = var.log_total_retention_days

  depends_on = [module.aks]
}

# --- Réseau -----------------------------------------------------------------------------------------------------

module "network" {
  source = "../../modules/network"

  name                = local.name
  resource_group_name = azurerm_resource_group.this.name
  location            = azurerm_resource_group.this.location
  address_space       = [var.vnet_cidr]

  subnets = {
    # Pas de NSG ici : AKS gère le sien sur les nodes, et un NSG mal réglé casse le trafic du plan de contrôle.
    aks = {
      address_prefixes = [local.cidr_aks]
    }
    postgres = {
      address_prefixes = [local.cidr_postgres]
      delegation = {
        name    = "postgres-flexible"
        service = "Microsoft.DBforPostgreSQL/flexibleServers"
        actions = ["Microsoft.Network/virtualNetworks/subnets/join/action"]
      }
      # Seuls les nodes AKS joignent Postgres. Le trafic interne au sous-réseau reste permis (réplication HA).
      nsg_rules = concat(
        [
          { name = "allow-aks-postgres", priority = 100, access = "Allow", protocol = "Tcp", source_address_prefixes = [local.cidr_aks], destination_port_ranges = ["5432"] },
          { name = "allow-intra-subnet", priority = 110, access = "Allow", protocol = "*", source_address_prefixes = [local.cidr_postgres], destination_port_ranges = ["*"] },
        ],
        # Runners self-hosted : exécution du script sql/001-app-roles.sql (création des rôles Postgres).
        length(var.private_endpoint_allowed_cidrs) > 0 ? [
          { name = "allow-runners-postgres", priority = 120, access = "Allow", protocol = "Tcp", source_address_prefixes = var.private_endpoint_allowed_cidrs, destination_port_ranges = ["5432"] },
        ] : [],
        [
          { name = "deny-all-inbound", priority = 4096, access = "Deny", protocol = "*", source_address_prefixes = ["*"], destination_port_ranges = ["*"] },
        ],
      )
    }
    pe = {
      address_prefixes = [local.cidr_pe]
      # "Enabled" : les NSG s'appliquent aussi aux Private Endpoints (désactivé par défaut par Azure).
      private_endpoint_network_policies = "Enabled"
      nsg_rules = [
        { name = "allow-aks-https", priority = 100, access = "Allow", protocol = "Tcp", source_address_prefixes = [local.cidr_aks], destination_port_ranges = ["443"] },
        # Runners CI self-hosted (prod) : écriture des secrets Key Vault, push d'images ACR.
        { name = "allow-runners-https", priority = 110, access = "Allow", protocol = "Tcp", source_address_prefixes = length(var.private_endpoint_allowed_cidrs) > 0 ? var.private_endpoint_allowed_cidrs : [local.cidr_aks], destination_port_ranges = ["443"] },
        { name = "deny-all-inbound", priority = 4096, access = "Deny", protocol = "*", source_address_prefixes = ["*"], destination_port_ranges = ["*"] },
      ]
    }
  }

  nat_subnet_keys = ["aks"]
  nat_zones       = var.zones

  private_dns_zones = {
    postgres = "${local.name}.private.postgres.database.azure.com"
    keyvault = "privatelink.vaultcore.azure.net"
    acr      = "privatelink.azurecr.io"
  }

  tags = local.tags
}

# --- AKS --------------------------------------------------------------------------------------------------------

module "aks" {
  source = "../../modules/aks"

  name                       = local.name
  resource_group_name        = azurerm_resource_group.this.name
  location                   = azurerm_resource_group.this.location
  tenant_id                  = data.azurerm_client_config.current.tenant_id
  subnet_id                  = module.network.subnet_ids["aks"]
  log_analytics_workspace_id = azurerm_log_analytics_workspace.this.id

  kubernetes_version              = var.kubernetes_version
  sku_tier                        = var.aks_sku_tier
  private_cluster_enabled         = var.aks_private_cluster_enabled
  run_command_enabled             = !var.aks_private_cluster_enabled
  api_server_authorized_ip_ranges = var.aks_api_server_authorized_ip_ranges
  zones                           = var.zones
  system_node_pool                = var.aks_system_node_pool
  apps_node_pool                  = var.aks_apps_node_pool

  # Filtrage FQDN du trafic sortant (ACNS, payant) : utilisé par la CiliumNetworkPolicy du chart.
  advanced_networking_security_enabled = var.aks_fqdn_filtering_enabled

  tags = local.tags
}

# Accès à l'API Kubernetes : Azure RBAC pour Kubernetes (local_account_disabled), aucun RoleBinding Kubernetes géré
# ici. Personne d'autre n'a de rôle sur le plan de données du cluster (Owner / Contributor de l'abonnement n'en
# donnent pas). "Cluster User Role" ne sert qu'à récupérer le kubeconfig Entra (listClusterUserCredential).
# - Groupe plateforme : administrateur du cluster ; il applique deploy/k8s/policies (ValidatingAdmissionPolicy des
#   ServiceAccounts d'External Secrets), installe ESO et les CRD.
# - Déployeur CI : "RBAC Admin" limité au namespace payment (CRD comprises : ExternalSecret, SecretStore,
#   CiliumNetworkPolicy), sans aucun droit sur les objets cluster : il ne peut ni modifier ni supprimer la
#   politique d'admission. C'est lui seul qui crée des ExternalSecret, donc qui lit le coffre par ESO.
locals {
  aks_rbac = {
    platform_user  = { principal_id = var.aks_cluster_admin_group_object_id, role = "Azure Kubernetes Service Cluster User Role", scope = module.aks.id }
    platform_admin = { principal_id = var.aks_cluster_admin_group_object_id, role = "Azure Kubernetes Service RBAC Cluster Admin", scope = module.aks.id }
    deployer_user  = { principal_id = var.aks_namespace_deployer_principal_id, role = "Azure Kubernetes Service Cluster User Role", scope = module.aks.id }
    # Portée namespace : <id du cluster>/namespaces/<nom> (le namespace n'a pas besoin d'exister).
    deployer_namespace = { principal_id = var.aks_namespace_deployer_principal_id, role = "Azure Kubernetes Service RBAC Admin", scope = "${module.aks.id}/namespaces/${local.k8s_namespace}" }
  }
}

resource "azurerm_role_assignment" "aks" {
  for_each = local.aks_rbac

  scope                = each.value.scope
  role_definition_name = each.value.role
  principal_id         = each.value.principal_id
}

# --- Registre d'images ------------------------------------------------------------------------------------------

module "acr" {
  source = "../../modules/acr"

  name                       = "acr${local.name_az}"
  resource_group_name        = azurerm_resource_group.this.name
  location                   = azurerm_resource_group.this.location
  sku                        = var.acr_sku
  log_analytics_workspace_id = azurerm_log_analytics_workspace.this.id

  public_network_access_enabled = var.acr_public_network_access_enabled

  pull_principal_ids = {
    aks_kubelet = module.aks.kubelet_object_id
  }

  private_endpoint = var.acr_sku == "Premium" ? {
    subnet_id           = module.network.subnet_ids["pe"]
    private_dns_zone_id = module.network.private_dns_zone_ids["acr"]
  } : null

  tags = local.tags
}

# --- Identités workload ------------------------------------------------------------------------------------------
# Un pod obtient un token Entra d'une identité managée sans aucun secret : AKS signe le token du ServiceAccount,
# Entra ID vérifie la signature via l'OIDC issuer et l'identité fédérée (sujet = namespace + ServiceAccount).
# DEUX identités distinctes, jamais partagées :
# - ESO (id-...-eso) : lecture de Key Vault par External Secrets Operator, via des ServiceAccounts sur lesquels
#   aucun pod ne tourne (payment-eso, payment-migrations-eso) ;
# - appli (id-...-app) : connexion à Postgres avec un token Entra (db_passwordless), AUCUN rôle Key Vault. Un pod
#   compromis obtient un token Postgres (droits DML de payment_app), pas les secrets du coffre.

resource "azurerm_user_assigned_identity" "eso" {
  name                = "id-${local.name}-eso"
  resource_group_name = azurerm_resource_group.this.name
  location            = azurerm_resource_group.this.location
  tags                = local.tags

  lifecycle {
    postcondition {
      condition     = !contains([for a in values(var.postgres_entra_administrators) : a.object_id], self.principal_id)
      error_message = "L'identité ESO ne doit pas être administrateur Entra de Postgres."
    }
  }
}

# ServiceAccount du SecretStore de l'appli (payment-keyvault) : aucun pod ne tourne avec.
resource "azurerm_federated_identity_credential" "eso" {
  name      = "fic-${local.k8s_namespace}-${local.k8s_eso_service_account}"
  parent_id = azurerm_user_assigned_identity.eso.id # resource_group_name : déprécié en 4.x, déduit du parent
  audience  = ["api://AzureADTokenExchange"]
  issuer    = module.aks.oidc_issuer_url
  subject   = "system:serviceaccount:${local.k8s_namespace}:${local.k8s_eso_service_account}"
}

# Même identité ESO, ServiceAccount du SecretStore des migrations (créé en hook Helm pre-install, avant les objets
# ordinaires de la release) : External Secrets peut lire Key Vault avant même le premier démarrage de l'appli.
resource "azurerm_federated_identity_credential" "payment_migrations_eso" {
  name      = "fic-${local.k8s_namespace}-payment-migrations-eso"
  parent_id = azurerm_user_assigned_identity.eso.id
  audience  = ["api://AzureADTokenExchange"]
  issuer    = module.aks.oidc_issuer_url
  subject   = "system:serviceaccount:${local.k8s_namespace}:payment-migrations-eso"

  # Azure refuse les écritures concurrentes d'identités fédérées sur une même identité (409 Conflict) :
  # Terraform les crée donc l'une après l'autre.
  depends_on = [azurerm_federated_identity_credential.eso]
}

# Identité de l'APPLI : son nom est aussi celui du rôle Postgres (../../sql/002-app-entra-principal.sql) et le
# DB_USER du chart (postgres.entra.principalName). Créée seulement en mode passwordless.
resource "azurerm_user_assigned_identity" "payment_app" {
  count = var.db_passwordless ? 1 : 0

  name                = "id-${local.name}-app"
  resource_group_name = azurerm_resource_group.this.name
  location            = azurerm_resource_group.this.location
  tags                = local.tags

  lifecycle {
    # L'appli ne doit jamais pouvoir administrer le serveur (créer des rôles, lire toutes les bases).
    postcondition {
      condition     = !contains([for a in values(var.postgres_entra_administrators) : a.object_id], self.principal_id)
      error_message = "L'identité de l'appli ne doit pas être administrateur Entra de Postgres."
    }
  }
}

resource "azurerm_federated_identity_credential" "payment_app" {
  count = var.db_passwordless ? 1 : 0

  name      = "fic-${local.k8s_namespace}-${local.k8s_service_account}"
  parent_id = azurerm_user_assigned_identity.payment_app[0].id
  audience  = ["api://AzureADTokenExchange"]
  issuer    = module.aks.oidc_issuer_url
  subject   = "system:serviceaccount:${local.k8s_namespace}:${local.k8s_service_account}"
}

# --- Key Vault --------------------------------------------------------------------------------------------------

module "keyvault" {
  source = "../../modules/keyvault"

  name                          = "kv-${local.name}"
  resource_group_name           = azurerm_resource_group.this.name
  location                      = azurerm_resource_group.this.location
  tenant_id                     = data.azurerm_client_config.current.tenant_id
  soft_delete_retention_days    = var.key_vault_soft_delete_retention_days
  public_network_access_enabled = var.key_vault_public_network_access_enabled
  network_default_action        = var.key_vault_network_default_action
  allowed_ip_ranges             = var.deployer_ip_ranges
  log_analytics_workspace_id    = azurerm_log_analytics_workspace.this.id

  role_assignments = {
    # Principal explicite (identité d'apply de l'environnement), pas « celui qui lance Terraform » : un plan lancé
    # par quelqu'un d'autre ne doit pas déplacer le rôle.
    deployer = {
      role         = "Key Vault Secrets Officer" # secrets applicatifs créés à la main (rôles Postgres, clé AES...)
      principal_id = var.key_vault_secrets_officer_principal_id
    }
    # Lecture seule, par External Secrets Operator uniquement. L'identité de l'appli n'a AUCUN rôle ici.
    eso = {
      role         = "Key Vault Secrets User"
      principal_id = azurerm_user_assigned_identity.eso.principal_id
    }
  }

  private_endpoint = {
    subnet_id           = module.network.subnet_ids["pe"]
    private_dns_zone_id = module.network.private_dns_zone_ids["keyvault"]
  }

  tags = local.tags
}

# Coffre ADMIN : uniquement les secrets d'administration (PG-ADMIN-PASSWORD). Ni l'identité ESO ni celle de l'appli
# n'y ont de rôle : même en cas de compromission du pod (ou d'ESO), le mot de passe admin du serveur reste hors
# d'atteinte.
# Un seul coffre ne suffit pas : un rôle par secret n'est possible que pour des secrets créés par Terraform.
module "keyvault_admin" {
  source = "../../modules/keyvault"

  name                          = "kv-${local.name}-adm"
  resource_group_name           = azurerm_resource_group.this.name
  location                      = azurerm_resource_group.this.location
  tenant_id                     = data.azurerm_client_config.current.tenant_id
  soft_delete_retention_days    = var.key_vault_soft_delete_retention_days
  public_network_access_enabled = var.key_vault_public_network_access_enabled
  network_default_action        = var.key_vault_network_default_action
  allowed_ip_ranges             = var.deployer_ip_ranges
  log_analytics_workspace_id    = azurerm_log_analytics_workspace.this.id

  role_assignments = {
    deployer = {
      role         = "Key Vault Secrets Officer"
      principal_id = var.key_vault_secrets_officer_principal_id
    }
  }

  private_endpoint = {
    subnet_id           = module.network.subnet_ids["pe"]
    private_dns_zone_id = module.network.private_dns_zone_ids["keyvault"]
  }

  tags = local.tags
}

# --- PostgreSQL -------------------------------------------------------------------------------------------------

# Ressource éphémère : le mot de passe existe le temps du plan/apply, il n'est jamais écrit dans le state.
# Il n'est consommé que par des attributs write-only (Postgres et le secret Key Vault), poussés à la même
# version : les deux restent cohérents.
ephemeral "random_password" "postgres_admin" {
  length           = 32
  special          = true
  override_special = "-_.~" # caractères sans risque dans une URL JDBC ou un fichier .env
}

module "postgres" {
  source = "../../modules/postgres"

  name                       = local.name
  resource_group_name        = azurerm_resource_group.this.name
  location                   = azurerm_resource_group.this.location
  tenant_id                  = data.azurerm_client_config.current.tenant_id
  log_analytics_workspace_id = azurerm_log_analytics_workspace.this.id

  sku_name                     = var.postgres_sku_name
  zone                         = length(var.zones) > 0 ? var.zones[0] : null
  high_availability            = var.postgres_high_availability
  backup_retention_days        = var.postgres_backup_retention_days
  geo_redundant_backup_enabled = var.postgres_geo_redundant_backup

  delegated_subnet_id = module.network.subnet_ids["postgres"]
  private_dns_zone_id = module.network.private_dns_zone_ids["postgres"]

  administrator_password         = ephemeral.random_password.postgres_admin.result
  administrator_password_version = var.postgres_password_version
  entra_administrators           = var.postgres_entra_administrators

  tags = local.tags
}

# Mot de passe ADMIN du serveur : réservé à l'administration (création des rôles, voir ../../sql/001-app-roles.sql).
# Il n'est PAS exposé à l'appli. db_passwordless (défaut) : l'appli n'a plus de mot de passe du tout (token Entra de
# son identité) ; sinon, l'ExternalSecret lit DB-USER / DB-PASSWORD (rôle payment_app), créés hors Terraform.
resource "azurerm_key_vault_secret" "pg_admin_password" {
  name             = "PG-ADMIN-PASSWORD"
  key_vault_id     = module.keyvault_admin.id # coffre admin ; attend la propagation RBAC (time_sleep du module)
  value_wo         = ephemeral.random_password.postgres_admin.result
  value_wo_version = var.postgres_password_version
  content_type     = "password"
  # Pas d'expiration_date : un secret expiré n'est plus lisible, la rotation se fait en incrémentant
  # postgres_password_version (voir .checkov.yaml, CKV_AZURE_41).
}
