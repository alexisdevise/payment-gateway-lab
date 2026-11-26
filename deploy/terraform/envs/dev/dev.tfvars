# Dev : le moins cher possible, sans zones ni HA. Une prod (envs/prod/prod.tfvars) changerait surtout ces valeurs :
#   zones = ["1", "2", "3"], aks_sku_tier = "Standard", aks_private_cluster_enabled = true, acr_sku = "Premium",
#   postgres_sku_name = "GP_Standard_D2ds_v5", postgres_high_availability = true, postgres_geo_redundant_backup = true,
#   postgres_backup_retention_days = 35.
environment = "dev"
location    = "francecentral"
zones       = []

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

key_vault_soft_delete_retention_days = 7

# IP publique de ton poste, ex. ["203.0.113.10/32"] (curl ifconfig.me) : nécessaire pour écrire DB-PASSWORD.
deployer_ip_ranges = []
