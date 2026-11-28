# PostgreSQL Flexible Server injecté dans le VNet (sous-réseau délégué) : aucune IP publique, accès privé seulement.
# HA, sauvegardes (PITR), patchs mineurs : gérés par Azure. C'est la raison pour laquelle la base n'est pas
# un StatefulSet dans AKS comme en local avec kind.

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
  name                = "psql-${var.name}" # donne le FQDN psql-<name>.postgres.database.azure.com
  resource_group_name = var.resource_group_name
  location            = var.location
  version             = var.postgres_version
  sku_name            = var.sku_name
  storage_mb          = var.storage_mb
  storage_tier        = var.storage_tier
  auto_grow_enabled   = true # le disque grossit seul plutôt que de bloquer les écritures quand il est plein
  zone                = var.zone

  delegated_subnet_id           = var.delegated_subnet_id
  private_dns_zone_id           = var.private_dns_zone_id
  public_network_access_enabled = false

  backup_retention_days        = var.backup_retention_days
  geo_redundant_backup_enabled = var.geo_redundant_backup_enabled

  # Les deux modes. Entra ID : l'appli s'authentifie avec un token de son identité workload (plugin JDBC
  # azure-identity-extensions), sans mot de passe. Mot de passe : RÉSIDUEL, encore exigé par le migrateur
  # (payment_migrator, Job Flyway) et l'admin local pgadmin (bootstrap des rôles, secours si Entra ID est indisponible).
  # À couper (password_auth_enabled = false) quand le migrateur passera lui aussi en Entra ID.
  authentication {
    active_directory_auth_enabled = true
    password_auth_enabled         = true
    tenant_id                     = var.tenant_id
  }

  administrator_login = var.administrator_login
  # Attribut write-only (Terraform >= 1.11) : envoyé à Azure, JAMAIS écrit dans le state ni le plan.
  # Il n'est renvoyé que si administrator_password_wo_version change : on incrémente la version pour faire tourner
  # le mot de passe.
  administrator_password_wo         = var.administrator_password
  administrator_password_wo_version = var.administrator_password_version

  dynamic "high_availability" {
    for_each = var.high_availability ? [1] : []
    content {
      mode = "ZoneRedundant" # réplique synchrone dans une autre zone, bascule automatique
    }
  }

  tags = var.tags

  lifecycle {
    # Après une bascule HA, Azure inverse zone primaire et standby : sans ça, Terraform voudrait « réparer ».
    ignore_changes = [zone, high_availability[0].standby_availability_zone]
  }
}

resource "azurerm_postgresql_flexible_server_database" "this" {
  name      = var.database_name
  server_id = azurerm_postgresql_flexible_server.this.id
  charset   = "UTF8"
  collation = "en_US.utf8"

  lifecycle {
    prevent_destroy = true # la base de paiement ne se supprime pas par un terraform apply mal relu
  }
}

# Traçabilité : chaque connexion / déconnexion apparaît dans les journaux du serveur.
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

# Administrateurs Entra ID du serveur (les envs passent UN groupe d'équipe, jamais une identité workload) : ils
# créent le rôle Postgres de l'identité de l'appli (../../sql/002-app-entra-principal.sql), étape SQL hors
# Terraform. Un admin Entra est membre d'azure_pg_admin : il a les droits de pgadmin, pas ceux d'un superuser.
resource "azurerm_postgresql_flexible_server_active_directory_administrator" "this" {
  for_each = var.entra_administrators

  server_name         = azurerm_postgresql_flexible_server.this.name
  resource_group_name = var.resource_group_name
  tenant_id           = var.tenant_id
  object_id           = each.value.object_id
  principal_name      = each.key
  principal_type      = each.value.principal_type
}
