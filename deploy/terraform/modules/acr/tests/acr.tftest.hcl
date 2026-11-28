# Tests du module ACR, hors ligne (provider simulé).

mock_provider "azurerm" {}

variables {
  name                       = "acrpaymenttest"
  resource_group_name        = "rg-test"
  location                   = "francecentral"
  log_analytics_workspace_id = "/subscriptions/00000000-0000-0000-0000-000000000004/resourceGroups/rg-test/providers/Microsoft.OperationalInsights/workspaces/log-test"
  private_endpoint_input = {
    subnet_id           = "/subscriptions/00000000-0000-0000-0000-000000000000/resourceGroups/rg-test/providers/Microsoft.Network/virtualNetworks/vnet-test/subnets/snet-pe"
    private_dns_zone_id = "/subscriptions/00000000-0000-0000-0000-000000000000/resourceGroups/rg-test/providers/Microsoft.Network/privateDnsZones/privatelink.azurecr.io"
  }
}

run "basic_sans_private_endpoint" {
  command = plan

  assert {
    condition     = length(azurerm_private_endpoint.this) == 0
    error_message = "Aucun Private Endpoint ne doit être créé par défaut."
  }

  assert {
    condition     = azurerm_container_registry.this.admin_enabled == false
    error_message = "Le compte admin de l'ACR doit rester désactivé."
  }

  assert {
    condition     = azurerm_container_registry.this.public_network_access_enabled == true
    error_message = "Hors Premium, l'accès public ne peut pas être coupé : il doit rester true."
  }
}

run "premium_avec_private_endpoint" {
  command = plan

  variables {
    sku                           = "Premium"
    public_network_access_enabled = false
    private_endpoint              = var.private_endpoint_input
  }

  assert {
    condition     = length(azurerm_private_endpoint.this) == 1
    error_message = "En Premium avec private_endpoint, un Private Endpoint est attendu."
  }

  assert {
    condition     = azurerm_container_registry.this.public_network_access_enabled == false
    error_message = "En Premium, l'accès public doit suivre public_network_access_enabled."
  }
}

run "refuse_un_private_endpoint_hors_premium" {
  command = plan

  variables {
    sku              = "Basic"
    private_endpoint = var.private_endpoint_input
  }

  expect_failures = [var.private_endpoint]
}

run "refuse_un_nom_avec_tiret" {
  command = plan

  variables {
    name = "acr-payment"
  }

  expect_failures = [var.name]
}
