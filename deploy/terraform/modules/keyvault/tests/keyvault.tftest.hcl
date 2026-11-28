# Tests du module Key Vault, hors ligne (providers simulés).

mock_provider "azurerm" {}

mock_provider "time" {}

variables {
  name                       = "kv-payment-test-frc"
  resource_group_name        = "rg-test"
  location                   = "francecentral"
  tenant_id                  = "00000000-0000-0000-0000-000000000001"
  log_analytics_workspace_id = "/subscriptions/00000000-0000-0000-0000-000000000004/resourceGroups/rg-test/providers/Microsoft.OperationalInsights/workspaces/log-test"
  role_assignments = {
    deployer = {
      role         = "Key Vault Secrets Officer"
      principal_id = "00000000-0000-0000-0000-000000000007"
    }
    payment_app = {
      role         = "Key Vault Secrets User"
      principal_id = "00000000-0000-0000-0000-000000000008"
    }
  }
}

run "rbac_par_cle_et_coffre_ferme_par_defaut" {
  command = plan

  assert {
    condition     = toset(keys(azurerm_role_assignment.this)) == toset(["deployer", "payment_app"])
    error_message = "Une attribution de rôle par clé logique attendue (deployer, payment_app)."
  }

  assert {
    condition     = azurerm_role_assignment.this["payment_app"].role_definition_name == "Key Vault Secrets User"
    error_message = "L'appli ne doit avoir que la lecture des secrets."
  }

  assert {
    condition     = azurerm_key_vault.this.rbac_authorization_enabled && azurerm_key_vault.this.purge_protection_enabled
    error_message = "RBAC et purge protection sont obligatoires."
  }

  assert {
    condition     = azurerm_key_vault.this.network_acls[0].default_action == "Deny"
    error_message = "Par défaut, le pare-feu du coffre refuse (Deny)."
  }

  assert {
    condition     = length(azurerm_private_endpoint.this) == 0
    error_message = "Pas de Private Endpoint sans private_endpoint."
  }

  assert {
    condition     = time_sleep.rbac_propagation.create_duration == "90s"
    error_message = "L'attente de propagation RBAC doit précéder l'écriture des secrets."
  }
}

run "private_endpoint_et_dev_en_allow" {
  command = plan

  variables {
    network_default_action = "Allow"
    private_endpoint = {
      subnet_id           = "/subscriptions/00000000-0000-0000-0000-000000000004/resourceGroups/rg-test/providers/Microsoft.Network/virtualNetworks/vnet-test/subnets/snet-pe"
      private_dns_zone_id = "/subscriptions/00000000-0000-0000-0000-000000000004/resourceGroups/rg-test/providers/Microsoft.Network/privateDnsZones/privatelink.vaultcore.azure.net"
    }
  }

  assert {
    condition     = length(azurerm_private_endpoint.this) == 1
    error_message = "Un Private Endpoint est attendu."
  }

  assert {
    condition     = azurerm_key_vault.this.network_acls[0].default_action == "Allow"
    error_message = "network_default_action doit être appliqué."
  }
}

run "refuse_une_action_par_defaut_inconnue" {
  command = plan

  variables {
    network_default_action = "Maybe"
  }

  expect_failures = [var.network_default_action]
}

run "refuse_une_retention_hors_bornes" {
  command = plan

  variables {
    soft_delete_retention_days = 3
  }

  expect_failures = [var.soft_delete_retention_days]
}

run "refuse_un_filtre_ip_ouvert_a_tous" {
  command = plan

  variables {
    allowed_ip_ranges = ["0::/0"]
  }

  expect_failures = [var.allowed_ip_ranges]
}
