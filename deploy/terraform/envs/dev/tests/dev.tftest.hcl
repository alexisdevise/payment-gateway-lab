# Offline dev test, mirror of envs/prod: do the values of envs/dev/main.tf give the expected posture (cheap, public
# but filtered)? No Azure call.
# Run: terraform -chdir=deploy/terraform/envs/dev init -backend=false ; terraform -chdir=deploy/terraform/envs/dev test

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

# Run 1: real AKS module (ACR is overridden: the kubelet identity cannot be mocked).
run "dev_est_publique_filtree_et_sans_ha" {
  command = plan

  override_module {
    target = module.payment.module.acr
    outputs = {
      id           = "/subscriptions/00000000-0000-0000-0000-000000000004/resourceGroups/rg-payment-dev-frc/providers/Microsoft.ContainerRegistry/registries/acrpaymentdevfrc"
      name         = "acrpaymentdevfrc"
      login_server = "acrpaymentdevfrc.azurecr.io"
      sku          = "not-tested-in-this-run"
    }
  }

  assert {
    condition     = output.resource_group_name == "rg-payment-dev-frc"
    error_message = "Unexpected dev naming: ${output.resource_group_name}."
  }

  assert {
    condition     = output.posture.aks_sku_tier == "Free" && !output.posture.aks_private_cluster && output.posture.aks_run_command
    error_message = "AKS dev: Free SKU, public cluster (IP-filtered), run command available."
  }

  assert {
    condition     = output.posture.aks_fqdn_filtering
    error_message = "AKS dev: ACNS FQDN filtering expected (the chart's CiliumNetworkPolicy toFQDNs, as in prod)."
  }

  assert {
    condition     = output.posture.key_vault_public_access && output.posture.key_vault_default_action == "Allow"
    error_message = "Key Vault dev: public access set to Allow (GitHub-hosted runners), guarded by RBAC."
  }

  assert {
    condition     = !output.posture.postgres_ha && !output.posture.postgres_geo_backup
    error_message = "Postgres dev: no HA and no geo-redundant backup (cost)."
  }
}

# Run 2: real ACR module, AKS replaced by its outputs.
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
    error_message = "ACR dev: Basic SKU expected."
  }
}

run "refuse_dev_sans_ip_autorisee" {
  command = plan

  variables {
    aks_api_server_authorized_ip_ranges = []
  }

  expect_failures = [var.aks_api_server_authorized_ip_ranges]
}

# Passwordless: dedicated app identity (no Key Vault role), Entra admin = group, leftover password.
run "dev_est_passwordless" {
  command = plan

  override_module {
    target = module.payment.module.acr
    outputs = {
      id           = "/subscriptions/00000000-0000-0000-0000-000000000004/resourceGroups/rg-payment-dev-frc/providers/Microsoft.ContainerRegistry/registries/acrpaymentdevfrc"
      name         = "acrpaymentdevfrc"
      login_server = "acrpaymentdevfrc.azurecr.io"
      sku          = "not-tested-in-this-run"
    }
  }

  assert {
    condition     = output.posture.db_passwordless && output.posture.postgres_entra_auth
    error_message = "dev: the app must connect to Postgres with an Entra token (db_passwordless)."
  }

  assert {
    condition     = output.app_identity_name == "id-payment-dev-frc-app"
    error_message = "dev: app identity id-payment-dev-frc-app expected (= Postgres role and the chart's DB_USER)."
  }

  assert {
    condition     = output.posture.key_vault_role_keys == tolist(["deployer", "eso"])
    error_message = "dev: the app identity must have no Key Vault role (only deployer and eso)."
  }

  assert {
    condition     = output.posture.postgres_password_auth
    error_message = "dev: expected residual, password auth still enabled (migrator, pgadmin)."
  }
}
