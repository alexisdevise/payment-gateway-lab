# Environnement prod : mêmes modules que dev (../../stacks/payment), seules les valeurs changent.
# Prod = résilience zonale, SLA, accès privé partout, rétentions longues.

module "payment" {
  source = "../../stacks/payment"

  environment = "prod"
  location    = "francecentral"
  zones       = ["1", "2", "3"]
  vnet_cidr   = "10.21.0.0/16" # distinct de dev : les deux spokes peuvent être appairés au même hub

  aks_sku_tier                = "Standard" # SLA de l'API server
  aks_private_cluster_enabled = true       # API server sans IP publique, run command coupée : runner du VNet
  aks_fqdn_filtering_enabled  = true       # ACNS (payant) : HTTPS sortant vers les seuls FQDN des PSP
  aks_system_node_pool = {
    vm_size   = "Standard_D2s_v5"
    min_count = 3 # un node par zone
    max_count = 3
  }
  aks_apps_node_pool = {
    vm_size   = "Standard_D4s_v5"
    min_count = 3
    max_count = 9
  }

  # Premium : Private Endpoint. Accès publics coupés : les jobs prod tournent sur des runners self-hosted
  # dans un VNet appairé (vars.PROD_RUNNER_LABEL), qui passent par les Private Endpoints.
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
  postgres_high_availability     = true # réplique synchrone dans une autre zone
  postgres_backup_retention_days = 35   # maximum Azure
  postgres_geo_redundant_backup  = true # sauvegardes copiées dans la région appairée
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

  log_retention_days       = 90
  log_total_retention_days = 365 # un an d'audit (exigence courante PCI-DSS : 12 mois, dont 3 consultables)
}
