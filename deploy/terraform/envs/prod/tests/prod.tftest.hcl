# Offline prod test: do the values of envs/prod/main.tf pass every module validation (AKS included), and give the
# expected configuration? No Azure call.
# Run: terraform -chdir=deploy/terraform/envs/prod init -backend=false ; terraform -chdir=deploy/terraform/envs/prod test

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

  # The real AKS module is evaluated (its validations apply to the prod values). Only the id is set, since the
  # "apps" pool checks its format.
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

# Run 1: real AKS module. The AcrPull role needs the kubelet identity, which a mock cannot produce (computed
# block), so ACR is replaced by its outputs in this run only.
run "la_prod_est_resiliente_et_privee" {
  command = plan

  override_module {
    target = module.payment.module.acr
    outputs = {
      id           = "/subscriptions/00000000-0000-0000-0000-000000000004/resourceGroups/rg-payment-prod-frc/providers/Microsoft.ContainerRegistry/registries/acrpaymentprodfrc"
      name         = "acrpaymentprodfrc"
      login_server = "acrpaymentprodfrc.azurecr.io"
      sku          = "not-tested-in-this-run"
    }
  }

  assert {
    condition     = output.resource_group_name == "rg-payment-prod-frc"
    error_message = "Unexpected prod naming: ${output.resource_group_name}."
  }

  assert {
    condition     = output.posture.aks_sku_tier == "Standard" && output.posture.aks_private_cluster && !output.posture.aks_run_command
    error_message = "AKS prod: Standard SKU, private cluster and run command disabled expected."
  }

  assert {
    condition     = output.posture.aks_fqdn_filtering
    error_message = "AKS prod: ACNS FQDN filtering expected (outbound HTTPS to the PSPs only)."
  }

  assert {
    condition     = output.posture.postgres_ha && output.posture.postgres_geo_backup
    error_message = "Postgres prod: zone-redundant HA and geo-redundant backups expected."
  }

  assert {
    condition     = !output.posture.key_vault_public_access && !output.posture.key_vault_admin_public_access
    error_message = "Prod: both Key Vaults expected without public access."
  }

  assert {
    condition     = output.posture.log_total_retention_days == 365
    error_message = "Prod: 365 days of total audit log retention expected."
  }
}

# Run 2: real ACR module, AKS replaced by its outputs (including the kubelet identity).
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
    error_message = "Prod: Premium ACR expected (Private Endpoint, public access disabled)."
  }
}

# Passwordless: dedicated app identity (no Key Vault role), Entra admin = group, leftover password.
run "prod_est_passwordless" {
  command = plan

  override_module {
    target = module.payment.module.acr
    outputs = {
      id           = "/subscriptions/00000000-0000-0000-0000-000000000004/resourceGroups/rg-payment-prod-frc/providers/Microsoft.ContainerRegistry/registries/acrpaymentprodfrc"
      name         = "acrpaymentprodfrc"
      login_server = "acrpaymentprodfrc.azurecr.io"
      sku          = "not-tested-in-this-run"
    }
  }

  assert {
    condition     = output.posture.db_passwordless && output.posture.postgres_entra_auth
    error_message = "prod: the app must connect to Postgres with an Entra token (db_passwordless)."
  }

  assert {
    condition     = output.app_identity_name == "id-payment-prod-frc-app"
    error_message = "prod: app identity id-payment-prod-frc-app expected (= Postgres role and the chart's DB_USER)."
  }

  assert {
    condition     = output.posture.key_vault_role_keys == tolist(["deployer", "eso"])
    error_message = "prod: the app identity must have no Key Vault role (only deployer and eso)."
  }

  assert {
    condition     = output.posture.postgres_password_auth
    error_message = "prod: expected residual, password auth still enabled (migrator, pgadmin)."
  }
}
