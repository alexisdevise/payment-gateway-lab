# Tests de la stack payment (valeurs de dev), hors ligne : les providers sont simulés (mock_provider), aucun appel à Azure.
# Lancer : terraform -chdir=deploy/terraform/stacks/payment init ; terraform -chdir=deploy/terraform/stacks/payment test
#
# command = plan : on vérifie ce que Terraform VEUT créer. Seules les valeurs connues au plan (issues de la config)
# sont testables ; les id générés par Azure restent inconnus.

mock_provider "azurerm" {
  # Le provider valide le format de tenant_id (UUID) : la valeur aléatoire du mock ne passerait pas.
  override_data {
    target = data.azurerm_client_config.current
    values = {
      tenant_id       = "00000000-0000-0000-0000-000000000001"
      object_id       = "00000000-0000-0000-0000-000000000002"
      client_id       = "00000000-0000-0000-0000-000000000003"
      subscription_id = "00000000-0000-0000-0000-000000000004"
    }
  }
}

mock_provider "random" {}

mock_provider "time" {}

# AKS est remplacé par ses seuls outputs : sa configuration est testée dans modules/aks/tests. Ici on teste
# l'assemblage (nommage, adressage, validations) ; l'identité kubelet simulée alimente le rôle AcrPull.
override_module {
  target = module.aks
  outputs = {
    id                = "/subscriptions/00000000-0000-0000-0000-000000000004/resourceGroups/rg-payment-dev-frc/providers/Microsoft.ContainerService/managedClusters/aks-payment-dev-frc"
    name              = "aks-payment-dev-frc"
    oidc_issuer_url   = "https://francecentral.oic.prod-aks.azure.com/00000000-0000-0000-0000-000000000001/test/"
    kubelet_object_id = "00000000-0000-0000-0000-000000000006"
  }
}

# Valeurs communes à tous les run : celles d'envs/dev/main.tf.
variables {
  environment                            = "dev"
  key_vault_secrets_officer_principal_id = "00000000-0000-0000-0000-000000000007"
  aks_api_server_authorized_ip_ranges    = ["203.0.113.10/32"]
  aks_system_node_pool = {
    vm_size   = "Standard_B2s"
    min_count = 1
    max_count = 2
  }
  aks_apps_node_pool = {
    vm_size   = "Standard_B2ms"
    min_count = 1
    max_count = 3
  }
}

run "nommage_caf" {
  command = plan

  assert {
    condition     = azurerm_resource_group.this.name == "rg-payment-dev-frc"
    error_message = "Resource group : rg-<workload>-<env>-<région> attendu, obtenu ${azurerm_resource_group.this.name}."
  }

  assert {
    condition     = output.acr_name == "acrpaymentdevfrc"
    error_message = "Le nom d'ACR doit être sans tiret : ${output.acr_name}."
  }

  assert {
    condition     = azurerm_resource_group.this.tags["managed_by"] == "terraform" && azurerm_resource_group.this.tags["environment"] == "dev"
    error_message = "Tags obligatoires manquants sur le resource group."
  }
}

run "plan_d_adressage" {
  command = plan

  assert {
    condition     = output.subnet_address_prefixes["aks"] == tolist(["10.20.0.0/22"])
    error_message = "snet-aks doit être le /22 de tête du VNet."
  }

  assert {
    condition     = output.subnet_address_prefixes["postgres"] == tolist(["10.20.4.0/24"])
    error_message = "snet-postgres doit être 10.20.4.0/24 (juste après le /22 d'AKS)."
  }

  assert {
    condition     = output.subnet_address_prefixes["pe"] == tolist(["10.20.5.0/24"])
    error_message = "snet-pe doit être 10.20.5.0/24."
  }
}

run "plan_d_adressage_suit_le_vnet" {
  command = plan

  variables {
    vnet_cidr = "10.30.0.0/16"
  }

  assert {
    condition     = output.subnet_address_prefixes["aks"] == tolist(["10.30.0.0/22"]) && output.subnet_address_prefixes["pe"] == tolist(["10.30.5.0/24"])
    error_message = "Les sous-réseaux doivent être recalculés à partir de vnet_cidr."
  }
}

run "refuse_un_environnement_inconnu" {
  command = plan

  variables {
    environment = "qa"
  }

  expect_failures = [var.environment]
}

run "refuse_un_vnet_qui_n_est_pas_un_slash_16" {
  command = plan

  variables {
    vnet_cidr = "10.20.0.0/24"
  }

  expect_failures = [var.vnet_cidr]
}

run "refuse_un_officer_qui_n_est_pas_un_uuid" {
  command = plan

  variables {
    key_vault_secrets_officer_principal_id = "moi"
  }

  expect_failures = [var.key_vault_secrets_officer_principal_id]
}

run "refuse_des_runners_ouverts_a_tous" {
  command = plan

  variables {
    private_endpoint_allowed_cidrs = ["10.50.0.0/26", "0.0.0.0/0"]
  }

  expect_failures = [var.private_endpoint_allowed_cidrs]
}
