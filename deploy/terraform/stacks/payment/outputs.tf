# Le contrat entre Terraform (le socle) et Helm (l'appli) : ces valeurs alimentent les values du chart.
# Aucun secret ici : les secrets passent par Key Vault + External Secrets, jamais par un output.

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
  description = "Coffre des secrets d'administration (PG-ADMIN-PASSWORD) : aucun rôle pour l'appli."
  value       = module.keyvault_admin.vault_uri
}

output "db_url" {
  value = module.postgres.jdbc_url
}

output "workload_identity_client_id" {
  description = "Annotation azure.workload.identity/client-id du ServiceAccount payment/payment-app."
  value       = azurerm_user_assigned_identity.payment_app.client_id
}

output "egress_public_ip" {
  description = "IP sortante fixe à donner aux PSP."
  value       = module.network.nat_public_ip
}

output "tenant_id" {
  description = "Annotation azure.workload.identity/tenant-id du ServiceAccount."
  value       = data.azurerm_client_config.current.tenant_id
}

output "posture" {
  description = "Résilience / exposition de l'environnement, lues sur les ressources planifiées (revue, tests)."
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
    log_total_retention_days      = min(azurerm_log_analytics_workspace_table.audit["AzureDiagnostics"].total_retention_in_days, azurerm_log_analytics_workspace_table.audit["ContainerLogV2"].total_retention_in_days)
  }
}
