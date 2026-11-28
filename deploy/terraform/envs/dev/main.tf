# Environnement dev : uniquement des VALEURS. L'assemblage des modules est dans ../../stacks/payment.
# Dev = le moins cher possible : pas de zones, pas de HA, SKU d'entrée de gamme.

module "payment" {
  source = "../../stacks/payment"

  environment = "dev"
  location    = "francecentral"
  zones       = []
  vnet_cidr   = "10.20.0.0/16"

  aks_sku_tier                        = "Free"
  aks_private_cluster_enabled         = false
  aks_api_server_authorized_ip_ranges = var.aks_api_server_authorized_ip_ranges
  aks_fqdn_filtering_enabled          = true # ACNS (payant) : HTTPS sortant vers les seuls FQDN des PSP, comme en prod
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
  key_vault_network_default_action       = "Allow" # runners GitHub hébergés (IP changeantes) : la garde est RBAC
  key_vault_secrets_officer_principal_id = var.key_vault_secrets_officer_principal_id
  aks_cluster_admin_group_object_id      = var.aks_cluster_admin_group_object_id
  aks_namespace_deployer_principal_id    = var.aks_namespace_deployer_principal_id
  deployer_ip_ranges                     = var.deployer_ip_ranges

  postgres_sku_name              = "B_Standard_B1ms"
  postgres_high_availability     = false
  postgres_backup_retention_days = 7
  postgres_geo_redundant_backup  = false
  postgres_password_version      = var.postgres_password_version

  # Passwordless : l'appli se connecte avec un token Entra de son identité (id-payment-<env>-frc-app), sans
  # DB-PASSWORD. Administrateur Entra du serveur : un GROUPE (équipe DBA / plateforme), pas l'identité d'apply de la
  # CI ni une identité workload : il exécute sql/002-app-entra-principal.sql une fois par environnement.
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
