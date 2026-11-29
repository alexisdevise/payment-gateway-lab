# "payment" stack: wires the modules together for ONE environment. Called by envs/dev and envs/prod, which only hold
# their values, their backend (one state per env) and their provider, so the wiring exists once. One directory per
# env rather than Terraform workspaces: a directory is easier to review and to isolate in CI.

data "azurerm_client_config" "current" {}

locals {
  # CAF naming convention: <type>-<workload>-<env>-<region>, e.g. aks-payment-dev-frc.
  name    = "${var.workload}-${var.environment}-${var.location_short}"
  name_az = replace(local.name, "-", "") # for resources that do not allow dashes (ACR)

  tags = merge(var.tags, {
    workload    = var.workload
    environment = var.environment
    managed_by  = "terraform"
  })

  # Kubernetes identities: namespace and ServiceAccounts of the deploy/helm/payment-app chart.
  k8s_namespace           = "payment"
  k8s_service_account     = "payment-app" # app pods (serviceAccount.name)
  k8s_eso_service_account = "payment-eso" # app SecretStore (secrets.externalSecrets.serviceAccountName)

  # Address plan, computed (cidrsubnet(base, added bits, index)) rather than copied by hand.
  cidr_aks      = cidrsubnet(var.vnet_cidr, 6, 0) # /22: nodes only (pods use overlay)
  cidr_postgres = cidrsubnet(var.vnet_cidr, 8, 4) # /24
  cidr_pe       = cidrsubnet(var.vnet_cidr, 8, 5) # /24: Private Endpoints
}

resource "azurerm_resource_group" "this" {
  name     = "rg-${local.name}"
  location = var.location
  tags     = local.tags
}

# --- Logs -------------------------------------------------------------------------------------------------------

resource "azurerm_log_analytics_workspace" "this" {
  name                = "log-${local.name}"
  resource_group_name = azurerm_resource_group.this.name
  location            = azurerm_resource_group.this.location
  sku                 = "PerGB2018"
  retention_in_days   = var.log_retention_days # "interactive" (queryable) retention, the most expensive
  # No shared key (primary_shared_key): ingestion and queries through Entra ID only (AKS agents use MSI).
  local_authentication_enabled = false
  tags                         = local.tags
}

# Audit logs (Key Vault, AKS, Postgres, ACR) go to AzureDiagnostics, app logs (ECS JSON stdout) to ContainerLogV2
# (Container Insights, through the DCR in modules/aks). Total retention is longer than interactive retention:
# beyond it, data is archived (restorable, cheap).
# ContainerLogV2 only exists in the workspace once Container Insights is on, so the cluster comes first.
resource "azurerm_log_analytics_workspace_table" "audit" {
  for_each = toset(["AzureDiagnostics", "ContainerLogV2"])

  name                    = each.key
  workspace_id            = azurerm_log_analytics_workspace.this.id
  retention_in_days       = var.log_retention_days
  total_retention_in_days = var.log_total_retention_days

  depends_on = [module.aks]
}

# --- Network ----------------------------------------------------------------------------------------------------

module "network" {
  source = "../../modules/network"

  name                = local.name
  resource_group_name = azurerm_resource_group.this.name
  location            = azurerm_resource_group.this.location
  address_space       = [var.vnet_cidr]

  subnets = {
    # No NSG here: AKS manages its own on the nodes, and a misconfigured NSG breaks control-plane traffic.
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
      # Only the AKS nodes reach Postgres. Traffic inside the subnet stays allowed (HA replication).
      nsg_rules = concat(
        [
          { name = "allow-aks-postgres", priority = 100, access = "Allow", protocol = "Tcp", source_address_prefixes = [local.cidr_aks], destination_port_ranges = ["5432"] },
          { name = "allow-intra-subnet", priority = 110, access = "Allow", protocol = "*", source_address_prefixes = [local.cidr_postgres], destination_port_ranges = ["*"] },
        ],
        # Self-hosted runners: run sql/001-app-roles.sql (Postgres roles).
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
      # "Enabled": NSGs also apply to Private Endpoints (off by default in Azure).
      private_endpoint_network_policies = "Enabled"
      nsg_rules = [
        { name = "allow-aks-https", priority = 100, access = "Allow", protocol = "Tcp", source_address_prefixes = [local.cidr_aks], destination_port_ranges = ["443"] },
        # Self-hosted CI runners (prod): write Key Vault secrets, push ACR images.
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

  # FQDN filtering of egress (ACNS, paid): used by the chart's CiliumNetworkPolicy.
  advanced_networking_security_enabled = var.aks_fqdn_filtering_enabled

  tags = local.tags
}

# Kubernetes API access: Azure RBAC for Kubernetes (local_account_disabled), no Kubernetes RoleBinding managed here.
# Nobody else has a role on the cluster data plane (subscription Owner / Contributor do not grant one). "Cluster User
# Role" only fetches the Entra kubeconfig (listClusterUserCredential).
# - Platform group: cluster admin; applies deploy/k8s/policies (ValidatingAdmissionPolicy for the External Secrets
#   ServiceAccounts), installs ESO and the CRDs.
# - CI deployer: "RBAC Admin" scoped to the payment namespace (CRDs included: ExternalSecret, SecretStore,
#   CiliumNetworkPolicy), with no right on cluster-scoped objects, so it can neither change nor delete the admission
#   policy. It is the only one creating ExternalSecrets, hence the only one reading the vault through ESO.
locals {
  aks_rbac = {
    platform_user  = { principal_id = var.aks_cluster_admin_group_object_id, role = "Azure Kubernetes Service Cluster User Role", scope = module.aks.id }
    platform_admin = { principal_id = var.aks_cluster_admin_group_object_id, role = "Azure Kubernetes Service RBAC Cluster Admin", scope = module.aks.id }
    deployer_user  = { principal_id = var.aks_namespace_deployer_principal_id, role = "Azure Kubernetes Service Cluster User Role", scope = module.aks.id }
    # Namespace scope: <cluster id>/namespaces/<name> (the namespace does not need to exist yet).
    deployer_namespace = { principal_id = var.aks_namespace_deployer_principal_id, role = "Azure Kubernetes Service RBAC Admin", scope = "${module.aks.id}/namespaces/${local.k8s_namespace}" }
  }
}

resource "azurerm_role_assignment" "aks" {
  for_each = local.aks_rbac

  scope                = each.value.scope
  role_definition_name = each.value.role
  principal_id         = each.value.principal_id
}

# --- Container registry -----------------------------------------------------------------------------------------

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

# --- Workload identities ----------------------------------------------------------------------------------------
# A pod gets an Entra token for a managed identity without any secret: AKS signs the ServiceAccount token, Entra ID
# checks the signature through the OIDC issuer and the federated identity (subject = namespace + ServiceAccount).
# TWO separate identities, never shared:
# - ESO (id-...-eso): Key Vault reads by External Secrets Operator, through ServiceAccounts no pod runs as
#   (payment-eso, payment-migrations-eso);
# - app (id-...-app): Postgres login with an Entra token (db_passwordless), NO Key Vault role. A compromised pod
#   gets a Postgres token (payment_app DML rights), not the vault secrets.

resource "azurerm_user_assigned_identity" "eso" {
  name                = "id-${local.name}-eso"
  resource_group_name = azurerm_resource_group.this.name
  location            = azurerm_resource_group.this.location
  tags                = local.tags

  lifecycle {
    postcondition {
      condition     = !contains([for a in values(var.postgres_entra_administrators) : a.object_id], self.principal_id)
      error_message = "The ESO identity must not be a Postgres Entra administrator."
    }
  }
}

# ServiceAccount of the app SecretStore (payment-keyvault): no pod runs as it.
resource "azurerm_federated_identity_credential" "eso" {
  name      = "fic-${local.k8s_namespace}-${local.k8s_eso_service_account}"
  parent_id = azurerm_user_assigned_identity.eso.id # resource_group_name: deprecated in 4.x, derived from the parent
  audience  = ["api://AzureADTokenExchange"]
  issuer    = module.aks.oidc_issuer_url
  subject   = "system:serviceaccount:${local.k8s_namespace}:${local.k8s_eso_service_account}"
}

# Same ESO identity, ServiceAccount of the migrations SecretStore (created by a pre-install Helm hook, before the
# ordinary release objects): External Secrets can read Key Vault before the app first starts.
resource "azurerm_federated_identity_credential" "payment_migrations_eso" {
  name      = "fic-${local.k8s_namespace}-payment-migrations-eso"
  parent_id = azurerm_user_assigned_identity.eso.id
  audience  = ["api://AzureADTokenExchange"]
  issuer    = module.aks.oidc_issuer_url
  subject   = "system:serviceaccount:${local.k8s_namespace}:payment-migrations-eso"

  # Azure rejects concurrent federated-credential writes on the same identity (409 Conflict), so Terraform creates
  # them one after the other.
  depends_on = [azurerm_federated_identity_credential.eso]
}

# APP identity: its name is also the Postgres role name (../../sql/002-app-entra-principal.sql) and the chart's
# DB_USER (postgres.entra.principalName). Only created in passwordless mode.
resource "azurerm_user_assigned_identity" "payment_app" {
  count = var.db_passwordless ? 1 : 0

  name                = "id-${local.name}-app"
  resource_group_name = azurerm_resource_group.this.name
  location            = azurerm_resource_group.this.location
  tags                = local.tags

  lifecycle {
    # The app must never be able to administer the server (create roles, read every database).
    postcondition {
      condition     = !contains([for a in values(var.postgres_entra_administrators) : a.object_id], self.principal_id)
      error_message = "The app identity must not be a Postgres Entra administrator."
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
    # Explicit principal (the environment's apply identity), not "whoever runs Terraform": a plan run by someone
    # else must not move the role.
    deployer = {
      role         = "Key Vault Secrets Officer" # app secrets created by hand (Postgres roles, AES key...)
      principal_id = var.key_vault_secrets_officer_principal_id
    }
    # Read-only, for External Secrets Operator only. The app identity has NO role here.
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

# ADMIN vault: administration secrets only (PG-ADMIN-PASSWORD). Neither the ESO nor the app identity has a role on
# it: even if the pod (or ESO) is compromised, the server admin password stays out of reach.
# One vault is not enough: per-secret roles are only possible for secrets created by Terraform.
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

# Ephemeral resource: the password only exists during plan/apply and is never written to the state. It is only
# consumed by write-only attributes (Postgres and the Key Vault secret), pushed with the same version, so both stay
# consistent.
ephemeral "random_password" "postgres_admin" {
  length           = 32
  special          = true
  override_special = "-_.~" # characters that are safe in a JDBC URL or a .env file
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

# Server ADMIN password: administration only (role creation, see ../../sql/001-app-roles.sql). It is NOT exposed
# to the app. db_passwordless (default): the app has no password at all (Entra token of its identity); otherwise
# the ExternalSecret reads DB-USER / DB-PASSWORD (payment_app role), created outside Terraform.
resource "azurerm_key_vault_secret" "pg_admin_password" {
  name             = "PG-ADMIN-PASSWORD"
  key_vault_id     = module.keyvault_admin.id # admin vault; waits for RBAC propagation (the module's time_sleep)
  value_wo         = ephemeral.random_password.postgres_admin.result
  value_wo_version = var.postgres_password_version
  content_type     = "password"
  # No expiration_date: an expired secret can no longer be read; rotate by incrementing postgres_password_version
  # (see .checkov.yaml, CKV_AZURE_41).
}
