# prod environment: same modules as dev (../../stacks/payment), only the values change.
# prod = zonal resilience, SLA, private access everywhere, long retention.

module "payment" {
  source = "../../stacks/payment"

  environment = "prod"
  location    = "francecentral"
  zones       = ["1", "2", "3"]
  vnet_cidr   = "10.21.0.0/16" # distinct from dev: both spokes can be peered with the same hub

  aks_sku_tier                = "Standard" # API server SLA
  aks_private_cluster_enabled = true       # API server with no public IP, run command off: runner in the VNet
  aks_fqdn_filtering_enabled  = true       # ACNS (paid): outbound HTTPS to the PSP FQDNs only
  aks_system_node_pool = {
    vm_size   = "Standard_D2s_v5"
    min_count = 3 # one node per zone
    max_count = 3
  }
  aks_apps_node_pool = {
    vm_size   = "Standard_D4s_v5"
    min_count = 3
    max_count = 9
  }

  # Premium: Private Endpoint. Public access off: prod jobs run on self-hosted runners in a peered VNet
  # (vars.PROD_RUNNER_LABEL), which go through the Private Endpoints.
  acr_sku                                 = "Premium"
  acr_public_network_access_enabled       = false
  key_vault_public_network_access_enabled = false
  key_vault_network_default_action        = "Deny"
  private_endpoint_allowed_cidrs          = var.runner_cidrs

  key_vault_soft_delete_retention_days   = 90
  key_vault_secrets_officer_principal_id = var.key_vault_secrets_officer_principal_id
  aks_cluster_admin_group_object_id      = var.aks_cluster_admin_group_object_id
  aks_namespace_deployer_principal_id    = var.aks_namespace_deployer_principal_id
  deployer_ip_ranges                     = var.deployer_ip_ranges

  postgres_sku_name              = "GP_Standard_D2ds_v5"
  postgres_high_availability     = true # synchronous replica in another zone
  postgres_backup_retention_days = 35   # Azure maximum
  postgres_geo_redundant_backup  = true # backups copied to the paired region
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

  log_retention_days       = 90
  log_total_retention_days = 365 # one year of audit (common PCI-DSS requirement: 12 months, 3 of them queryable)
}
