# Key Vault for the app secrets (AES key of the consumer payloads, API key hashes, DB password).
#
# Terraform creates the vault and the access rights, NOT the business secrets: the AES key is shared with the
# consumer apps and generated outside Terraform (otherwise it would end up in clear in the state).
# In the cluster, External Secrets Operator reads the vault with the workload identity and creates the
# "payment-secrets" Secret (same name as locally on kind), so the app manifests do not change.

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
  name                = var.name # globally unique in Azure, 3-24 characters
  resource_group_name = var.resource_group_name
  location            = var.location
  tenant_id           = var.tenant_id
  sku_name            = "standard"

  rbac_authorization_enabled = true # Azure RBAC rather than access policies (legacy, harder to audit)
  purge_protection_enabled   = true # a deleted secret cannot be purged before the retention period ends
  soft_delete_retention_days = var.soft_delete_retention_days

  # Data-plane access:
  #  - dev:  public access, default_action = "Allow"; protection relies on Entra ID + RBAC (no key, no access
  #          policy). GitHub-hosted runners have changing IPs, so an IP filter would block them.
  #  - prod: public access off; self-hosted runners in the VNet go through the Private Endpoint.
  public_network_access_enabled = var.public_network_access_enabled
  network_acls {
    default_action = var.network_default_action
    bypass         = "AzureServices"
    ip_rules       = var.allowed_ip_ranges
  }

  tags = var.tags
}

# Data-plane roles, least privilege: the app READS (Secrets User), only the deployer WRITES.
resource "azurerm_role_assignment" "this" {
  for_each = var.role_assignments

  scope                = azurerm_key_vault.this.id
  role_definition_name = each.value.role
  principal_id         = each.value.principal_id
}

# Azure RBAC propagation: a freshly assigned role can take minutes to apply on the data plane. Without this wait,
# writing a secret right after fails with 403 on the first apply.
resource "time_sleep" "rbac_propagation" {
  create_duration = "90s"

  triggers = {
    role_assignments = join(",", [for k in sort(keys(azurerm_role_assignment.this)) : azurerm_role_assignment.this[k].id])
  }
}

# Audit log (who read which secret, when) to Log Analytics.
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
