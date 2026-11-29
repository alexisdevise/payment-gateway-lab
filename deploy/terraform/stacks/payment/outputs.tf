# The contract between Terraform (the platform) and Helm (the app): these values feed the chart values.
# No secret here: secrets go through Key Vault + External Secrets, never through an output.

output "aks_name" {
  value = module.aks.name
}

output "resource_group_name" {
  value = azurerm_resource_group.this.name
}

output "subnet_address_prefixes" {
  value = module.network.subnet_address_prefixes
}

output "acr_name" {
  value = module.acr.name
}

output "acr_login_server" {
  value = module.acr.login_server
}

output "key_vault_uri" {
  value = module.keyvault.vault_uri
}

output "key_vault_admin_uri" {
  description = "Vault of the administration secrets (PG-ADMIN-PASSWORD): no role for the app."
  value       = module.keyvault_admin.vault_uri
}

output "db_url" {
  value = module.postgres.jdbc_url
}

output "app_identity_client_id" {
  description = "azure.workload.identity/client-id annotation of the payment/payment-app ServiceAccount (Entra auth to Postgres). null without db_passwordless."
  value       = one(azurerm_user_assigned_identity.payment_app[*].client_id)
}

output "app_identity_name" {
  description = "Name of the app Postgres role (sql/002-app-entra-principal.sql) and the chart's DB_USER (postgres.entra.principalName)."
  value       = one(azurerm_user_assigned_identity.payment_app[*].name)
}

output "app_identity_principal_id" {
  description = "Entra object id of the app identity: argument of pgaadauth_create_principal_with_oid (not a secret)."
  value       = one(azurerm_user_assigned_identity.payment_app[*].principal_id)
}

output "eso_identity_client_id" {
  description = "azure.workload.identity/client-id annotation of the payment-eso and payment-migrations-eso ServiceAccounts (External Secrets)."
  value       = azurerm_user_assigned_identity.eso.client_id
}

output "egress_public_ip" {
  description = "Fixed outbound IP to give to the PSPs."
  value       = module.network.nat_public_ip
}

output "tenant_id" {
  description = "azure.workload.identity/tenant-id annotation of the ServiceAccounts."
  value       = data.azurerm_client_config.current.tenant_id
}

output "posture" {
  description = "Resilience / exposure of the environment, read from the planned resources (review, tests)."
  value = {
    aks_sku_tier                  = module.aks.sku_tier
    aks_private_cluster           = module.aks.private_cluster_enabled
    aks_run_command               = module.aks.run_command_enabled
    aks_fqdn_filtering            = module.aks.advanced_networking_security_enabled
    postgres_ha                   = module.postgres.high_availability_enabled
    postgres_geo_backup           = module.postgres.geo_redundant_backup_enabled
    acr_sku                       = module.acr.sku
    key_vault_public_access       = module.keyvault.public_network_access_enabled
    key_vault_default_action      = module.keyvault.network_default_action
    key_vault_admin_public_access = module.keyvault_admin.public_network_access_enabled
    key_vault_role_keys           = module.keyvault.role_assignment_keys # who has a role on the app vault
    key_vault_admin_role_keys     = module.keyvault_admin.role_assignment_keys
    db_passwordless               = var.db_passwordless
    postgres_entra_auth           = module.postgres.active_directory_auth_enabled
    postgres_password_auth        = module.postgres.password_auth_enabled
    log_total_retention_days      = min(azurerm_log_analytics_workspace_table.audit["AzureDiagnostics"].total_retention_in_days, azurerm_log_analytics_workspace_table.audit["ContainerLogV2"].total_retention_in_days)
  }
}
