# Key Vault des secrets applicatifs (clé AES des payloads consommateurs, hash des clés API, mot de passe DB).
#
# Terraform crée le coffre et les droits, PAS les secrets métier : la clé AES est partagée avec les applis
# consommatrices et générée hors Terraform (sinon elle finirait en clair dans le state).
# Dans le cluster, External Secrets Operator lit le coffre avec l'identité workload et crée le Secret
# "payment-secrets" (même nom qu'en local avec kind) : les manifests de l'appli ne changent pas.

terraform {
  required_version = ">= 1.11"

  required_providers {
    azurerm = {
      source  = "hashicorp/azurerm"
      version = "~> 4.40"
    }
    time = {
      source  = "hashicorp/time"
      version = "~> 0.13"
    }
  }
}

resource "azurerm_key_vault" "this" {
  name                = var.name # global à Azure, 3-24 caractères
  resource_group_name = var.resource_group_name
  location            = var.location
  tenant_id           = var.tenant_id
  sku_name            = "standard"

  rbac_authorization_enabled = true # RBAC Azure plutôt que les access policies (héritées, non auditables pareil)
  purge_protection_enabled   = true # un secret supprimé ne peut pas être purgé avant la fin de la rétention
  soft_delete_retention_days = var.soft_delete_retention_days

  # Accès au plan de données :
  #  - dev  : accès public, default_action = "Allow" ; la protection repose sur Entra ID + RBAC (pas de clé ni
  #           d'access policy). Les runners GitHub hébergés ont des IP changeantes : un filtre IP les bloquerait.
  #  - prod : accès public coupé ; runners self-hosted dans le VNet, qui passent par le Private Endpoint.
  public_network_access_enabled = var.public_network_access_enabled
  network_acls {
    default_action = var.network_default_action
    bypass         = "AzureServices"
    ip_rules       = var.allowed_ip_ranges
  }

  tags = var.tags
}

# Rôles du plan de données. Le moindre privilège : l'appli LIT (Secrets User), seul le déployeur ÉCRIT.
resource "azurerm_role_assignment" "this" {
  for_each = var.role_assignments

  scope                = azurerm_key_vault.this.id
  role_definition_name = each.value.role
  principal_id         = each.value.principal_id
}

# Propagation RBAC Azure : un rôle tout juste attribué peut mettre plusieurs minutes à être effectif sur le plan
# de données. Sans cette attente, l'écriture d'un secret juste après échoue en 403 au premier apply.
resource "time_sleep" "rbac_propagation" {
  create_duration = "90s"

  triggers = {
    role_assignments = join(",", [for k in sort(keys(azurerm_role_assignment.this)) : azurerm_role_assignment.this[k].id])
  }
}

# Journal d'audit (qui a lu quel secret, quand) vers Log Analytics.
resource "azurerm_monitor_diagnostic_setting" "this" {
  name                       = "diag-${var.name}"
  target_resource_id         = azurerm_key_vault.this.id
  log_analytics_workspace_id = var.log_analytics_workspace_id

  enabled_log {
    category = "AuditEvent"
  }
}

resource "azurerm_private_endpoint" "this" {
  count = var.private_endpoint == null ? 0 : 1

  name                = "pe-${var.name}"
  resource_group_name = var.resource_group_name
  location            = var.location
  subnet_id           = var.private_endpoint.subnet_id

  private_service_connection {
    name                           = "psc-${var.name}"
    private_connection_resource_id = azurerm_key_vault.this.id
    subresource_names              = ["vault"]
    is_manual_connection           = false
  }

  private_dns_zone_group {
    name                 = "default"
    private_dns_zone_ids = [var.private_endpoint.private_dns_zone_id]
  }

  tags = var.tags
}
