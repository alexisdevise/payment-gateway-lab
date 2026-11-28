# Test hors ligne de la prod : les valeurs de envs/prod/main.tf passent-elles toutes les validations des modules
# (AKS compris), et donnent-elles bien la configuration attendue ? Aucun appel à Azure.
# Lancer : terraform -chdir=deploy/terraform/envs/prod init -backend=false ; terraform -chdir=deploy/terraform/envs/prod test

mock_provider "azurerm" {
  override_data {
    target = module.payment.data.azurerm_client_config.current
    values = {
      tenant_id       = "00000000-0000-0000-0000-000000000001"
      object_id       = "00000000-0000-0000-0000-000000000002"
      client_id       = "00000000-0000-0000-0000-000000000003"
      subscription_id = "00000000-0000-0000-0000-000000000004"
    }
  }

  # Le vrai module AKS est évalué (ses validations s'appliquent aux valeurs de prod). On ne fixe que l'id,
  # dont le format est vérifié par le pool "apps".
  override_resource {
    target          = module.payment.module.aks.azurerm_kubernetes_cluster.this
    override_during = plan
    values = {
      id              = "/subscriptions/00000000-0000-0000-0000-000000000004/resourceGroups/rg-payment-prod-frc/providers/Microsoft.ContainerService/managedClusters/aks-payment-prod-frc"
      oidc_issuer_url = "https://francecentral.oic.prod-aks.azure.com/00000000-0000-0000-0000-000000000001/test/"
    }
  }
}

mock_provider "random" {}

mock_provider "time" {}

variables {
  key_vault_secrets_officer_principal_id = "00000000-0000-0000-0000-000000000007"
  aks_cluster_admin_group_object_id      = "00000000-0000-0000-0000-000000000009"
  aks_namespace_deployer_principal_id    = "00000000-0000-0000-0000-00000000000a"
  postgres_entra_admin_group = {
    display_name = "grp-payment-dba-prod"
    object_id    = "00000000-0000-0000-0000-000000000008"
  }
}

# Run 1 : vrai module AKS. Le rôle AcrPull attend l'identité kubelet, qu'un mock ne sait pas produire (bloc
# calculé) : l'ACR est remplacé par ses outputs dans ce run seulement.
run "la_prod_est_resiliente_et_privee" {
  command = plan

  override_module {
    target = module.payment.module.acr
    outputs = {
      id           = "/subscriptions/00000000-0000-0000-0000-000000000004/resourceGroups/rg-payment-prod-frc/providers/Microsoft.ContainerRegistry/registries/acrpaymentprodfrc"
      name         = "acrpaymentprodfrc"
      login_server = "acrpaymentprodfrc.azurecr.io"
      sku          = "non-testé-dans-ce-run"
    }
  }

  assert {
    condition     = output.resource_group_name == "rg-payment-prod-frc"
    error_message = "Nommage prod inattendu : ${output.resource_group_name}."
  }

  assert {
    condition     = output.posture.aks_sku_tier == "Standard" && output.posture.aks_private_cluster && !output.posture.aks_run_command
    error_message = "AKS prod : SKU Standard, cluster privé et run command coupée attendus."
  }

  assert {
    condition     = output.posture.aks_fqdn_filtering
    error_message = "AKS prod : filtrage FQDN ACNS attendu (HTTPS sortant vers les seuls PSP)."
  }

  assert {
    condition     = output.posture.postgres_ha && output.posture.postgres_geo_backup
    error_message = "Postgres prod : HA zonale et sauvegardes géo-redondantes attendues."
  }

  assert {
    condition     = !output.posture.key_vault_public_access && !output.posture.key_vault_admin_public_access
    error_message = "Prod : les deux Key Vault sans accès public attendus."
  }

  assert {
    condition     = output.posture.log_total_retention_days == 365
    error_message = "Prod : 365 jours de rétention totale des journaux d'audit attendus."
  }
}

# Run 2 : vrai module ACR, AKS remplacé par ses outputs (dont l'identité kubelet).
run "la_prod_a_un_acr_premium" {
  command = plan

  override_module {
    target = module.payment.module.aks
    outputs = {
      id                      = "/subscriptions/00000000-0000-0000-0000-000000000004/resourceGroups/rg-payment-prod-frc/providers/Microsoft.ContainerService/managedClusters/aks-payment-prod-frc"
      name                    = "aks-payment-prod-frc"
      oidc_issuer_url         = "https://francecentral.oic.prod-aks.azure.com/00000000-0000-0000-0000-000000000001/test/"
      kubelet_object_id       = "00000000-0000-0000-0000-000000000006"
      sku_tier                = "Standard"
      private_cluster_enabled = true
      run_command_enabled     = false
    }
  }

  assert {
    condition     = output.posture.acr_sku == "Premium"
    error_message = "Prod : ACR Premium attendu (Private Endpoint, accès public coupé)."
  }
}

# Passwordless : identité dédiée de l'appli (sans rôle Key Vault), admin Entra = groupe, mot de passe résiduel.
run "prod_est_passwordless" {
  command = plan

  override_module {
    target = module.payment.module.acr
    outputs = {
      id           = "/subscriptions/00000000-0000-0000-0000-000000000004/resourceGroups/rg-payment-prod-frc/providers/Microsoft.ContainerRegistry/registries/acrpaymentprodfrc"
      name         = "acrpaymentprodfrc"
      login_server = "acrpaymentprodfrc.azurecr.io"
      sku          = "non-testé-dans-ce-run"
    }
  }

  assert {
    condition     = output.posture.db_passwordless && output.posture.postgres_entra_auth
    error_message = "prod : l'appli doit se connecter à Postgres avec un token Entra (db_passwordless)."
  }

  assert {
    condition     = output.app_identity_name == "id-payment-prod-frc-app"
    error_message = "prod : identité de l'appli id-payment-prod-frc-app attendue (= rôle Postgres et DB_USER du chart)."
  }

  assert {
    condition     = output.posture.key_vault_role_keys == tolist(["deployer", "eso"])
    error_message = "prod : l'identité de l'appli ne doit avoir aucun rôle sur Key Vault (seuls deployer et eso)."
  }

  assert {
    condition     = output.posture.postgres_password_auth
    error_message = "prod : résiduel attendu, auth par mot de passe encore active (migrateur, pgadmin)."
  }
}
