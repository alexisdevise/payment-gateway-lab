# Environnement dev : assemble les modules. Un autre environnement (prod) = un autre dossier avec ses tfvars et
# son propre state, plutôt que des workspaces Terraform (un dossier se relit et s'isole mieux, surtout en CI).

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

  # Identité de l'appli dans Kubernetes : namespace et ServiceAccount de deploy/k8s (et du futur chart Helm).
  k8s_namespace       = "payment"
  k8s_service_account = "payment-app"
}

resource "azurerm_resource_group" "this" {
  name     = "rg-${local.name}"
  location = var.location
  tags     = local.tags
}

resource "azurerm_log_analytics_workspace" "this" {
  name                = "log-${local.name}"
  resource_group_name = azurerm_resource_group.this.name
  location            = azurerm_resource_group.this.location
  sku                 = "PerGB2018"
  retention_in_days   = var.log_retention_days
  tags                = local.tags
}

# --- Réseau -----------------------------------------------------------------------------------------------------

module "network" {
  source = "../../modules/network"

  name                = local.name
  resource_group_name = azurerm_resource_group.this.name
  location            = azurerm_resource_group.this.location
  address_space       = [var.vnet_cidr]

  # cidrsubnet(base, bits ajoutés, index) : le plan d'adressage est calculé, pas recopié à la main.
  subnets = {
    aks = {
      address_prefixes = [cidrsubnet(var.vnet_cidr, 6, 0)] # /22 : nodes seulement (pods en overlay)
    }
    postgres = {
      address_prefixes = [cidrsubnet(var.vnet_cidr, 8, 4)] # /24
      delegation = {
        name    = "postgres-flexible"
        service = "Microsoft.DBforPostgreSQL/flexibleServers"
        actions = ["Microsoft.Network/virtualNetworks/subnets/join/action"]
      }
    }
    pe = {
      address_prefixes = [cidrsubnet(var.vnet_cidr, 8, 5)] # /24 : Private Endpoints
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

  kubernetes_version      = var.kubernetes_version
  sku_tier                = var.aks_sku_tier
  private_cluster_enabled = var.aks_private_cluster_enabled
  zones                   = var.zones
  system_node_pool        = var.aks_system_node_pool
  apps_node_pool          = var.aks_apps_node_pool

  tags = local.tags
}

# --- Registre d'images ------------------------------------------------------------------------------------------

module "acr" {
  source = "../../modules/acr"

  name                = "acr${local.name_az}"
  resource_group_name = azurerm_resource_group.this.name
  location            = azurerm_resource_group.this.location
  sku                 = var.acr_sku

  pull_principal_ids = {
    aks_kubelet = module.aks.kubelet_object_id
  }

  private_endpoint = var.acr_sku == "Premium" ? {
    subnet_id           = module.network.subnet_ids["pe"]
    private_dns_zone_id = module.network.private_dns_zone_ids["acr"]
  } : null

  tags = local.tags
}

# --- Identité workload de l'appli -------------------------------------------------------------------------------
# Le pod (ServiceAccount payment/payment-app) obtient un token Entra de cette identité, sans aucun secret :
# AKS signe le token du ServiceAccount, Entra ID vérifie la signature via l'OIDC issuer et la règle ci-dessous.

resource "azurerm_user_assigned_identity" "payment_app" {
  name                = "id-${local.name}-app"
  resource_group_name = azurerm_resource_group.this.name
  location            = azurerm_resource_group.this.location
  tags                = local.tags
}

resource "azurerm_federated_identity_credential" "payment_app" {
  name                = "fic-${local.k8s_namespace}-${local.k8s_service_account}"
  resource_group_name = azurerm_resource_group.this.name
  parent_id           = azurerm_user_assigned_identity.payment_app.id
  audience            = ["api://AzureADTokenExchange"]
  issuer              = module.aks.oidc_issuer_url
  subject             = "system:serviceaccount:${local.k8s_namespace}:${local.k8s_service_account}"
}

# --- Key Vault --------------------------------------------------------------------------------------------------

module "keyvault" {
  source = "../../modules/keyvault"

  name                       = "kv-${local.name}"
  resource_group_name        = azurerm_resource_group.this.name
  location                   = azurerm_resource_group.this.location
  tenant_id                  = data.azurerm_client_config.current.tenant_id
  soft_delete_retention_days = var.key_vault_soft_delete_retention_days
  allowed_ip_ranges          = var.deployer_ip_ranges

  role_assignments = {
    deployer = {
      role         = "Key Vault Secrets Officer" # écrit DB-PASSWORD ci-dessous ; les autres secrets à la main
      principal_id = data.azurerm_client_config.current.object_id
    }
    payment_app = {
      role         = "Key Vault Secrets User" # lecture seule, via External Secrets Operator
      principal_id = azurerm_user_assigned_identity.payment_app.principal_id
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

  name                = local.name
  resource_group_name = azurerm_resource_group.this.name
  location            = azurerm_resource_group.this.location
  tenant_id           = data.azurerm_client_config.current.tenant_id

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

# Noms des secrets = clés attendues par l'appli (tirets : les « _ » sont interdits dans Key Vault).
# L'ExternalSecret les remappe : DB-PASSWORD -> DB_PASSWORD dans le Secret Kubernetes "payment-secrets".
resource "azurerm_key_vault_secret" "db_password" {
  name             = "DB-PASSWORD"
  key_vault_id     = module.keyvault.id
  value_wo         = ephemeral.random_password.postgres_admin.result
  value_wo_version = var.postgres_password_version
  content_type     = "password"

  # Le rôle "Secrets Officer" doit être effectif avant l'écriture (propagation RBAC Azure : jusqu'à quelques min).
  depends_on = [module.keyvault]
}
