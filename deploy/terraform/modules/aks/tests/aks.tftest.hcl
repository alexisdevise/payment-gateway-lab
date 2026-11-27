# Tests du module AKS, hors ligne (provider simulé).

mock_provider "azurerm" {
  # Le pool "apps" valide le format de kubernetes_cluster_id : on fixe un id Azure plausible dès le plan.
  override_resource {
    target          = azurerm_kubernetes_cluster.this
    override_during = plan
    values = {
      id              = "/subscriptions/00000000-0000-0000-0000-000000000004/resourceGroups/rg-test/providers/Microsoft.ContainerService/managedClusters/aks-payment-test-frc"
      oidc_issuer_url = "https://francecentral.oic.prod-aks.azure.com/00000000-0000-0000-0000-000000000001/test/"
    }
  }
}

variables {
  name                            = "payment-test-frc"
  resource_group_name             = "rg-test"
  location                        = "francecentral"
  tenant_id                       = "00000000-0000-0000-0000-000000000001"
  subnet_id                       = "/subscriptions/00000000-0000-0000-0000-000000000004/resourceGroups/rg-test/providers/Microsoft.Network/virtualNetworks/vnet-test/subnets/snet-aks"
  api_server_authorized_ip_ranges = ["203.0.113.10/32"] # plage de documentation (RFC 5737)
  log_analytics_workspace_id      = "/subscriptions/00000000-0000-0000-0000-000000000004/resourceGroups/rg-test/providers/Microsoft.OperationalInsights/workspaces/log-test"
  system_node_pool = {
    vm_size   = "Standard_B2s"
    min_count = 1
    max_count = 2
  }
  apps_node_pool = {
    vm_size   = "Standard_B2ms"
    min_count = 1
    max_count = 3
  }
}

run "nommage_et_securite" {
  command = plan

  assert {
    condition     = azurerm_kubernetes_cluster.this.name == "aks-payment-test-frc"
    error_message = "Nom AKS : aks-<name> attendu."
  }

  assert {
    condition     = azurerm_kubernetes_cluster.this.local_account_disabled && azurerm_kubernetes_cluster.this.workload_identity_enabled && azurerm_kubernetes_cluster.this.oidc_issuer_enabled
    error_message = "Comptes locaux désactivés, Workload Identity et OIDC issuer sont obligatoires."
  }

  assert {
    condition     = azurerm_kubernetes_cluster.this.network_profile[0].outbound_type == "userAssignedNATGateway"
    error_message = "L'egress doit passer par la NAT Gateway (IP fixe pour les PSP)."
  }

  assert {
    condition     = azurerm_kubernetes_cluster.this.default_node_pool[0].only_critical_addons_enabled
    error_message = "Le pool système doit être réservé aux add-ons critiques."
  }

  assert {
    condition     = azurerm_kubernetes_cluster_node_pool.apps.mode == "User"
    error_message = "Le pool apps doit être un pool User."
  }
}

run "refuse_un_pool_apps_incoherent" {
  command = plan

  variables {
    apps_node_pool = {
      vm_size   = "Standard_B2ms"
      min_count = 4
      max_count = 2
    }
  }

  expect_failures = [var.apps_node_pool]
}

run "refuse_un_sku_inconnu" {
  command = plan

  variables {
    sku_tier = "Gold"
  }

  expect_failures = [var.sku_tier]
}

run "refuse_un_cluster_public_sans_filtre_ip" {
  command = plan

  variables {
    api_server_authorized_ip_ranges = []
  }

  expect_failures = [var.api_server_authorized_ip_ranges]
}

run "cluster_prive_sans_filtre_ip_accepte" {
  command = plan

  variables {
    private_cluster_enabled         = true
    run_command_enabled             = false
    api_server_authorized_ip_ranges = []
  }

  assert {
    condition     = azurerm_kubernetes_cluster.this.private_cluster_enabled && !azurerm_kubernetes_cluster.this.run_command_enabled
    error_message = "Cluster privé : run command coupée attendue."
  }
}
