# dev environment: VALUES only. The module wiring lives in ../../stacks/payment.
# dev = as cheap as possible: no zones, no HA, entry-level SKUs.

module "payment" {
  source = "../../stacks/payment"

  environment = "dev"
  location    = "francecentral"
  zones       = []
  vnet_cidr   = "10.20.0.0/16"

  aks_sku_tier                        = "Free"
  aks_private_cluster_enabled         = false
  aks_api_server_authorized_ip_ranges = var.aks_api_server_authorized_ip_ranges
  aks_fqdn_filtering_enabled          = true # ACNS (paid): outbound HTTPS to the PSP FQDNs only, as in prod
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

  acr_sku = "Basic"

  key_vault_soft_delete_retention_days   = 7
  key_vault_network_default_action       = "Allow" # GitHub-hosted runners (changing IPs): RBAC is the guard
  key_vault_secrets_officer_principal_id = var.key_vault_secrets_officer_principal_id
  aks_cluster_admin_group_object_id      = var.aks_cluster_admin_group_object_id
  aks_namespace_deployer_principal_id    = var.aks_namespace_deployer_principal_id
  deployer_ip_ranges                     = var.deployer_ip_ranges

  postgres_sku_name              = "B_Standard_B1ms"
  postgres_high_availability     = false
  postgres_backup_retention_days = 7
  postgres_geo_redundant_backup  = false
  postgres_password_version      = var.postgres_password_version

  # Passwordless: the app connects with an Entra token of its identity (id-payment-<env>-frc-app), with no
  # DB-PASSWORD. Entra admin of the server: a GROUP (DBA / platform team), not the CI apply identity nor a workload
  # identity; it runs sql/002-app-entra-principal.sql once per environment.
  db_passwordless = true
  postgres_entra_administrators = {
    (var.postgres_entra_admin_group.display_name) = {
      object_id      = var.postgres_entra_admin_group.object_id
      principal_type = "Group"
    }
  }

  log_retention_days       = 30
  log_total_retention_days = 90
}
