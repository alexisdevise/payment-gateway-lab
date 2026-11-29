# PostgreSQL module tests, offline (mocked provider).

mock_provider "azurerm" {}

variables {
  name                       = "payment-test-frc"
  resource_group_name        = "rg-test"
  location                   = "francecentral"
  tenant_id                  = "00000000-0000-0000-0000-000000000001"
  log_analytics_workspace_id = "/subscriptions/00000000-0000-0000-0000-000000000004/resourceGroups/rg-test/providers/Microsoft.OperationalInsights/workspaces/log-test"
  delegated_subnet_id        = "/subscriptions/00000000-0000-0000-0000-000000000000/resourceGroups/rg-test/providers/Microsoft.Network/virtualNetworks/vnet-test/subnets/snet-postgres"
  private_dns_zone_id        = "/subscriptions/00000000-0000-0000-0000-000000000000/resourceGroups/rg-test/providers/Microsoft.Network/privateDnsZones/payment-test-frc.private.postgres.database.azure.com"
  administrator_password     = "test-only-password-not-a-secret"
}

run "par_defaut_sans_ha_et_prive" {
  command = plan

  assert {
    condition     = length(azurerm_postgresql_flexible_server.this.high_availability) == 0
    error_message = "The high_availability block must be absent by default."
  }

  assert {
    condition     = azurerm_postgresql_flexible_server.this.public_network_access_enabled == false
    error_message = "The server must never be publicly exposed."
  }

  assert {
    condition     = azurerm_postgresql_flexible_server.this.authentication[0].active_directory_auth_enabled == true
    error_message = "Entra ID auth must be enabled (passwordless target)."
  }

  assert {
    condition     = azurerm_postgresql_flexible_server_database.this.name == "payment_db"
    error_message = "The database must be named payment_db, as locally."
  }
}

run "ha_zonale_en_general_purpose" {
  command = plan

  variables {
    sku_name          = "GP_Standard_D2ds_v5"
    high_availability = true
  }

  assert {
    condition     = azurerm_postgresql_flexible_server.this.high_availability[0].mode == "ZoneRedundant"
    error_message = "With high_availability = true, ZoneRedundant mode is expected."
  }
}

run "refuse_la_ha_en_burstable" {
  command = plan

  variables {
    sku_name          = "B_Standard_B1ms"
    high_availability = true
  }

  expect_failures = [var.high_availability]
}

run "refuse_une_retention_hors_bornes" {
  command = plan

  variables {
    backup_retention_days = 60
  }

  expect_failures = [var.backup_retention_days]
}

run "admin_entra_groupe_et_mot_de_passe_residuel" {
  command = plan

  variables {
    entra_administrators = {
      "grp-payment-dba-test" = {
        object_id      = "00000000-0000-0000-0000-000000000008"
        principal_type = "Group"
      }
    }
  }

  assert {
    condition = (
      azurerm_postgresql_flexible_server_active_directory_administrator.this["grp-payment-dba-test"].principal_type == "Group"
      && azurerm_postgresql_flexible_server_active_directory_administrator.this["grp-payment-dba-test"].object_id == "00000000-0000-0000-0000-000000000008"
      && azurerm_postgresql_flexible_server_active_directory_administrator.this["grp-payment-dba-test"].tenant_id == "00000000-0000-0000-0000-000000000001"
    )
    error_message = "The Entra administrator must match the given group (type, object id) and the server tenant."
  }

  assert {
    condition     = azurerm_postgresql_flexible_server.this.authentication[0].password_auth_enabled == true
    error_message = "Expected residual: password auth still enabled (migrator payment_migrator, pgadmin)."
  }
}

run "refuse_un_admin_entra_au_type_inconnu" {
  command = plan

  variables {
    entra_administrators = {
      "grp-payment-dba-test" = {
        object_id      = "00000000-0000-0000-0000-000000000008"
        principal_type = "ManagedIdentity"
      }
    }
  }

  expect_failures = [var.entra_administrators]
}

run "refuse_un_admin_entra_sans_uuid" {
  command = plan

  variables {
    entra_administrators = {
      "grp-payment-dba-test" = {
        object_id      = "grp-payment-dba-test"
        principal_type = "Group"
      }
    }
  }

  expect_failures = [var.entra_administrators]
}
