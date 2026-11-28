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

run "container_insights_par_dcr" {
  command = plan

  assert {
    condition     = contains(azurerm_monitor_data_collection_rule.container_insights.data_flow[0].streams, "Microsoft-ContainerLogV2")
    error_message = "La DCR Container Insights doit collecter ContainerLogV2."
  }

  assert {
    condition     = azurerm_monitor_data_collection_rule.container_insights.data_sources[0].extension[0].extension_name == "ContainerInsights"
    error_message = "La DCR doit porter l'extension ContainerInsights."
  }

  assert {
    condition     = azurerm_monitor_data_collection_rule_association.container_insights.name == "ContainerInsightsExtension"
    error_message = "La DCR doit être associée au cluster."
  }
}

run "refuse_un_filtre_ip_ouvert_a_tous" {
  command = plan

  variables {
    api_server_authorized_ip_ranges = ["0.0.0.0/0"]
  }

  expect_failures = [var.api_server_authorized_ip_ranges]
}

run "refuse_un_demi_internet_ipv4" {
  command = plan

  variables {
    api_server_authorized_ip_ranges = ["203.0.113.10/32", "0.0.0.0/1"]
  }

  expect_failures = [var.api_server_authorized_ip_ranges]
}

run "refuse_tout_ipv6" {
  command = plan

  variables {
    api_server_authorized_ip_ranges = ["0::/0"]
  }

  expect_failures = [var.api_server_authorized_ip_ranges]
}

run "refuse_un_cidr_mal_forme" {
  command = plan

  variables {
    api_server_authorized_ip_ranges = ["203.0.113.300/32"]
  }

  expect_failures = [var.api_server_authorized_ip_ranges]
}

run "accepte_un_slash_32_et_un_slash_24" {
  command = plan

  variables {
    api_server_authorized_ip_ranges = ["203.0.113.10/32", "198.51.100.0/24", "192.0.2.7"]
  }

  assert {
    condition     = length(azurerm_kubernetes_cluster.this.api_server_access_profile[0].authorized_ip_ranges) == 3
    error_message = "Les trois plages valides doivent être appliquées à l'API server."
  }
}

run "refuse_un_cidr_illisible" {
  command = plan

  variables {
    api_server_authorized_ip_ranges = ["abc/xyz"]
  }

  # Prouve le REFUS, pas le message : avec Terraform 1.17, expect_failures est satisfait même si la condition
  # échoue sur une erreur de fonction. Le try() de la validation garantit, lui, l'affichage du message prévu.
  expect_failures = [var.api_server_authorized_ip_ranges]
}

run "sans_acns_par_defaut" {
  command = plan

  assert {
    condition     = length(azurerm_kubernetes_cluster.this.network_profile[0].advanced_networking) == 0 && !output.advanced_networking_security_enabled
    error_message = "ACNS (payant) ne doit pas être activé par défaut."
  }
}

run "filtrage_fqdn_acns_sur_cilium" {
  command = plan

  variables {
    advanced_networking_security_enabled = true
  }

  assert {
    condition     = azurerm_kubernetes_cluster.this.network_profile[0].advanced_networking[0].security_enabled && !azurerm_kubernetes_cluster.this.network_profile[0].advanced_networking[0].observability_enabled
    error_message = "ACNS : volet sécurité (filtrage FQDN) seul attendu."
  }

  assert {
    condition     = azurerm_kubernetes_cluster.this.network_profile[0].network_data_plane == "cilium" && azurerm_kubernetes_cluster.this.network_profile[0].network_policy == "cilium"
    error_message = "Le filtrage FQDN ACNS exige le dataplane et les politiques Cilium."
  }

  assert {
    condition     = output.advanced_networking_security_enabled
    error_message = "L'output advanced_networking_security_enabled doit refléter le cluster planifié."
  }
}
