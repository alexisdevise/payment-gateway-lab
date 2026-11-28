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
  aks_cluster_admin_group_object_id      = "00000000-0000-0000-0000-000000000009"
  aks_namespace_deployer_principal_id    = "00000000-0000-0000-0000-00000000000a"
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
  # db_passwordless (défaut true) exige un administrateur Entra : le groupe passé par envs/<env>.
  postgres_entra_administrators = {
    "grp-payment-dba-dev" = {
      object_id      = "00000000-0000-0000-0000-000000000008"
      principal_type = "Group"
    }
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

# --- Passwordless : identités de l'appli et d'ESO séparées ----------------------------------------------------

run "identites_appli_et_eso_separees" {
  command = plan

  assert {
    condition     = azurerm_user_assigned_identity.payment_app[0].name == "id-payment-dev-frc-app" && azurerm_user_assigned_identity.eso.name == "id-payment-dev-frc-eso"
    error_message = "Identités attendues : id-payment-dev-frc-app (appli) et id-payment-dev-frc-eso (External Secrets)."
  }

  assert {
    condition     = azurerm_federated_identity_credential.payment_app[0].subject == "system:serviceaccount:payment:payment-app"
    error_message = "L'identité de l'appli doit être fédérée avec le ServiceAccount payment/payment-app (pods de l'appli)."
  }

  assert {
    condition     = azurerm_federated_identity_credential.payment_app[0].issuer == "https://francecentral.oic.prod-aks.azure.com/00000000-0000-0000-0000-000000000001/test/"
    error_message = "L'identité fédérée de l'appli doit faire confiance à l'OIDC issuer d'AKS."
  }

  assert {
    condition = (
      azurerm_federated_identity_credential.eso.subject == "system:serviceaccount:payment:payment-eso"
      && azurerm_federated_identity_credential.payment_migrations_eso.subject == "system:serviceaccount:payment:payment-migrations-eso"
    )
    error_message = "L'identité ESO ne doit être fédérée qu'avec les ServiceAccounts d'External Secrets (payment-eso, payment-migrations-eso)."
  }

  assert {
    condition     = output.posture.key_vault_role_keys == tolist(["deployer", "eso"]) && output.posture.key_vault_admin_role_keys == tolist(["deployer"])
    error_message = "Key Vault : seuls deployer et eso ont un rôle sur le coffre de l'appli (l'identité de l'appli n'en a AUCUN), seul deployer sur le coffre admin."
  }

  assert {
    condition     = output.posture.db_passwordless && output.posture.postgres_entra_auth
    error_message = "Passwordless : l'auth Entra ID doit être active sur le serveur."
  }

  assert {
    condition     = output.posture.postgres_password_auth
    error_message = "Résiduel attendu : l'auth par mot de passe reste active (migrateur, pgadmin) tant que le migrateur n'est pas en Entra ID."
  }
}

run "mode_mot_de_passe_sans_identite_appli" {
  command = plan

  variables {
    db_passwordless               = false
    postgres_entra_administrators = {}
  }

  assert {
    condition     = length(azurerm_user_assigned_identity.payment_app) == 0 && length(azurerm_federated_identity_credential.payment_app) == 0
    error_message = "Sans db_passwordless, pas d'identité de l'appli (ni d'identité fédérée) : rien ne l'utiliserait."
  }

  assert {
    condition     = output.app_identity_client_id == null && output.app_identity_name == null
    error_message = "Sans db_passwordless, les outputs de l'identité de l'appli doivent être null."
  }
}

run "refuse_passwordless_sans_admin_entra" {
  command = plan

  variables {
    postgres_entra_administrators = {}
  }

  expect_failures = [var.postgres_entra_administrators]
}

run "refuse_un_admin_entra_mal_forme" {
  command = plan

  variables {
    postgres_entra_administrators = {
      "grp-payment-dba-dev" = {
        object_id      = "00000000-0000-0000-0000-000000000008"
        principal_type = "Team"
      }
    }
  }

  expect_failures = [var.postgres_entra_administrators]
}

# L'identité de l'appli (ou d'ESO) passée comme administrateur Entra : refusée par la postcondition de l'identité.
run "refuse_l_identite_de_l_appli_comme_admin_entra" {
  command = plan

  override_resource {
    target          = azurerm_user_assigned_identity.payment_app
    override_during = plan
    values = {
      principal_id = "00000000-0000-0000-0000-000000000008"
    }
  }

  expect_failures = [azurerm_user_assigned_identity.payment_app]
}

run "refuse_l_identite_eso_comme_admin_entra" {
  command = plan

  override_resource {
    target          = azurerm_user_assigned_identity.eso
    override_during = plan
    values = {
      principal_id = "00000000-0000-0000-0000-000000000008"
    }
  }

  expect_failures = [azurerm_user_assigned_identity.eso]
}

run "rbac_aks_admin_cluster_et_deployeur_limite_au_namespace" {
  command = plan

  assert {
    condition     = azurerm_role_assignment.aks["deployer_namespace"].scope == "/subscriptions/00000000-0000-0000-0000-000000000004/resourceGroups/rg-payment-dev-frc/providers/Microsoft.ContainerService/managedClusters/aks-payment-dev-frc/namespaces/payment"
    error_message = "Le déployeur CI doit être admin du seul namespace payment."
  }
  assert {
    condition = alltrue([
      for k, a in azurerm_role_assignment.aks : a.scope != "/subscriptions/00000000-0000-0000-0000-000000000004/resourceGroups/rg-payment-dev-frc/providers/Microsoft.ContainerService/managedClusters/aks-payment-dev-frc" || a.role_definition_name == "Azure Kubernetes Service Cluster User Role"
      if a.principal_id == var.aks_namespace_deployer_principal_id
    ])
    error_message = "Le déployeur CI n'a, à la portée du cluster, que le rôle de récupération du kubeconfig."
  }
  assert {
    condition     = azurerm_role_assignment.aks["platform_admin"].scope == "/subscriptions/00000000-0000-0000-0000-000000000004/resourceGroups/rg-payment-dev-frc/providers/Microsoft.ContainerService/managedClusters/aks-payment-dev-frc"
    error_message = "L'administration du cluster est à la portée du cluster."
  }
  assert {
    condition     = length(azurerm_role_assignment.aks) == 4
    error_message = "Exactement 4 rôles sur le plan de données AKS (2 principaux)."
  }
}

run "refuse_un_deployeur_qui_est_aussi_admin_du_cluster" {
  command = plan

  variables {
    aks_namespace_deployer_principal_id = "00000000-0000-0000-0000-000000000009"
  }

  expect_failures = [var.aks_namespace_deployer_principal_id]
}
