# PostgreSQL Flexible Server injected into the VNet (delegated subnet): no public IP, private access only.
# HA, backups (PITR) and minor patches are handled by Azure, which is why the database is not a StatefulSet in AKS
# as it is locally on kind.

terraform {
  required_version = ">= 1.11"

  required_providers {
    azurerm = {
      source  = "hashicorp/azurerm"
      version = "~> 4.40"
    }
  }
}

resource "azurerm_postgresql_flexible_server" "this" {
  name                = "psql-${var.name}" # gives the FQDN psql-<name>.postgres.database.azure.com
  resource_group_name = var.resource_group_name
  location            = var.location
  version             = var.postgres_version
  sku_name            = var.sku_name
  storage_mb          = var.storage_mb
  storage_tier        = var.storage_tier
  auto_grow_enabled   = true # the disk grows by itself rather than blocking writes when full
  zone                = var.zone

  delegated_subnet_id           = var.delegated_subnet_id
  private_dns_zone_id           = var.private_dns_zone_id
  public_network_access_enabled = false

  backup_retention_days        = var.backup_retention_days
  geo_redundant_backup_enabled = var.geo_redundant_backup_enabled

  # Both modes. Entra ID: the app authenticates with a token of its workload identity (azure-identity-extensions
  # JDBC plugin), with no password. Password: LEFTOVER, still needed by the migrator (payment_migrator, Flyway Job)
  # and the local pgadmin admin (role bootstrap, fallback if Entra ID is unavailable).
  # Turn it off (password_auth_enabled = false) once the migrator moves to Entra ID too.
  authentication {
    active_directory_auth_enabled = true
    password_auth_enabled         = true
    tenant_id                     = var.tenant_id
  }

  administrator_login = var.administrator_login
  # Write-only attribute (Terraform >= 1.11): sent to Azure, NEVER written to the state or the plan. It is only
  # re-sent when administrator_password_wo_version changes: increment the version to rotate the password.
  administrator_password_wo         = var.administrator_password
  administrator_password_wo_version = var.administrator_password_version

  dynamic "high_availability" {
    for_each = var.high_availability ? [1] : []
    content {
      mode = "ZoneRedundant" # synchronous replica in another zone, automatic failover
    }
  }

  tags = var.tags

  lifecycle {
    # After an HA failover, Azure swaps the primary and standby zones: without this, Terraform would try to "fix" it.
    ignore_changes = [zone, high_availability[0].standby_availability_zone]
  }
}

resource "azurerm_postgresql_flexible_server_database" "this" {
  name      = var.database_name
  server_id = azurerm_postgresql_flexible_server.this.id
  charset   = "UTF8"
  collation = "en_US.utf8"

  lifecycle {
    prevent_destroy = true # the payment database is not deleted by a badly reviewed terraform apply
  }
}

# Traceability: every connection / disconnection shows up in the server logs.
resource "azurerm_postgresql_flexible_server_configuration" "this" {
  for_each = {
    log_connections    = "on"
    log_disconnections = "on"
  }

  name      = each.key
  server_id = azurerm_postgresql_flexible_server.this.id
  value     = each.value
}

resource "azurerm_monitor_diagnostic_setting" "this" {
  name                       = "diag-psql-${var.name}"
  target_resource_id         = azurerm_postgresql_flexible_server.this.id
  log_analytics_workspace_id = var.log_analytics_workspace_id

  enabled_log {
    category = "PostgreSQLLogs"
  }
}

# Entra ID admins of the server (the envs pass ONE team group, never a workload identity): they create the Postgres
# role of the app identity (../../sql/002-app-entra-principal.sql), a SQL step outside Terraform. An Entra admin is
# a member of azure_pg_admin: pgadmin rights, not superuser.
resource "azurerm_postgresql_flexible_server_active_directory_administrator" "this" {
  for_each = var.entra_administrators

  server_name         = azurerm_postgresql_flexible_server.this.name
  resource_group_name = var.resource_group_name
  tenant_id           = var.tenant_id
  object_id           = each.value.object_id
  principal_name      = each.key
  principal_type      = each.value.principal_type
}
