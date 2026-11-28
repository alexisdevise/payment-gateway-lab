# Test hors ligne de dev, symétrique de envs/prod : les valeurs de envs/dev/main.tf donnent-elles la posture
# attendue (économique, publique mais filtrée) ? Aucun appel à Azure.
# Lancer : terraform -chdir=deploy/terraform/envs/dev init -backend=false ; terraform -chdir=deploy/terraform/envs/dev test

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

  override_resource {
    target          = module.payment.module.aks.azurerm_kubernetes_cluster.this
    override_during = plan
    values = {
      id              = "/subscriptions/00000000-0000-0000-0000-000000000004/resourceGroups/rg-payment-dev-frc/providers/Microsoft.ContainerService/managedClusters/aks-payment-dev-frc"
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
    display_name = "grp-payment-dba-dev"
    object_id    = "00000000-0000-0000-0000-000000000008"
  }
  aks_api_server_authorized_ip_ranges = ["203.0.113.10/32"]
}

# Run 1 : vrai module AKS (l'ACR est remplacé : identité kubelet non simulable).
run "dev_est_publique_filtree_et_sans_ha" {
  command = plan

  override_module {
    target = module.payment.module.acr
    outputs = {
      id           = "/subscriptions/00000000-0000-0000-0000-000000000004/resourceGroups/rg-payment-dev-frc/providers/Microsoft.ContainerRegistry/registries/acrpaymentdevfrc"
      name         = "acrpaymentdevfrc"
      login_server = "acrpaymentdevfrc.azurecr.io"
      sku          = "non-testé-dans-ce-run"
    }
  }

  assert {
    condition     = output.resource_group_name == "rg-payment-dev-frc"
    error_message = "Nommage dev inattendu : ${output.resource_group_name}."
  }

  assert {
    condition     = output.posture.aks_sku_tier == "Free" && !output.posture.aks_private_cluster && output.posture.aks_run_command
    error_message = "AKS dev : SKU Free, cluster public (filtré par IP), run command disponible."
  }

  assert {
    condition     = output.posture.aks_fqdn_filtering
    error_message = "AKS dev : filtrage FQDN ACNS attendu (CiliumNetworkPolicy toFQDNs du chart, comme en prod)."
  }

  assert {
    condition     = output.posture.key_vault_public_access && output.posture.key_vault_default_action == "Allow"
    error_message = "Key Vault dev : accès public en Allow (runners GitHub hébergés), garde par RBAC."
  }

  assert {
    condition     = !output.posture.postgres_ha && !output.posture.postgres_geo_backup
    error_message = "Postgres dev : ni HA ni sauvegarde géo-redondante (coût)."
  }
}

# Run 2 : vrai module ACR, AKS remplacé par ses outputs.
run "dev_a_un_acr_basic" {
  command = plan

  override_module {
    target = module.payment.module.aks
    outputs = {
      id                      = "/subscriptions/00000000-0000-0000-0000-000000000004/resourceGroups/rg-payment-dev-frc/providers/Microsoft.ContainerService/managedClusters/aks-payment-dev-frc"
      name                    = "aks-payment-dev-frc"
      oidc_issuer_url         = "https://francecentral.oic.prod-aks.azure.com/00000000-0000-0000-0000-000000000001/test/"
      kubelet_object_id       = "00000000-0000-0000-0000-000000000006"
      sku_tier                = "Free"
      private_cluster_enabled = false
      run_command_enabled     = true
    }
  }

  assert {
    condition     = output.posture.acr_sku == "Basic"
    error_message = "ACR dev : SKU Basic attendu."
  }
}

run "refuse_dev_sans_ip_autorisee" {
  command = plan

  variables {
    aks_api_server_authorized_ip_ranges = []
  }

  expect_failures = [var.aks_api_server_authorized_ip_ranges]
}

# Passwordless : identité dédiée de l'appli (sans rôle Key Vault), admin Entra = groupe, mot de passe résiduel.
run "dev_est_passwordless" {
  command = plan

  override_module {
    target = module.payment.module.acr
    outputs = {
      id           = "/subscriptions/00000000-0000-0000-0000-000000000004/resourceGroups/rg-payment-dev-frc/providers/Microsoft.ContainerRegistry/registries/acrpaymentdevfrc"
      name         = "acrpaymentdevfrc"
      login_server = "acrpaymentdevfrc.azurecr.io"
      sku          = "non-testé-dans-ce-run"
    }
  }

  assert {
    condition     = output.posture.db_passwordless && output.posture.postgres_entra_auth
    error_message = "dev : l'appli doit se connecter à Postgres avec un token Entra (db_passwordless)."
  }

  assert {
    condition     = output.app_identity_name == "id-payment-dev-frc-app"
    error_message = "dev : identité de l'appli id-payment-dev-frc-app attendue (= rôle Postgres et DB_USER du chart)."
  }

  assert {
    condition     = output.posture.key_vault_role_keys == tolist(["deployer", "eso"])
    error_message = "dev : l'identité de l'appli ne doit avoir aucun rôle sur Key Vault (seuls deployer et eso)."
  }

  assert {
    condition     = output.posture.postgres_password_auth
    error_message = "dev : résiduel attendu, auth par mot de passe encore active (migrateur, pgadmin)."
  }
}
