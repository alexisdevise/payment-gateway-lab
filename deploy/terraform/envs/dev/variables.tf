variable "workload" {
  type    = string
  default = "payment"
}

variable "environment" {
  type = string

  validation {
    condition     = contains(["dev", "staging", "prod"], var.environment)
    error_message = "environment : dev, staging ou prod."
  }
}

variable "location" {
  type    = string
  default = "francecentral"
}

variable "location_short" {
  type    = string
  default = "frc"
}

variable "zones" {
  description = "Zones de disponibilité utilisées (AKS, NAT, Postgres). [] = non zonal."
  type        = list(string)
  default     = []
}

variable "tags" {
  type    = map(string)
  default = {}
}

variable "log_retention_days" {
  type    = number
  default = 30
}

# --- Réseau ---

variable "vnet_cidr" {
  description = "CIDR du VNet (/16 attendu : les sous-réseaux sont découpés avec cidrsubnet)."
  type        = string
  default     = "10.20.0.0/16"

  validation {
    condition     = can(cidrhost(var.vnet_cidr, 0)) && endswith(var.vnet_cidr, "/16")
    error_message = "vnet_cidr : un CIDR /16 valide."
  }
}

variable "deployer_ip_ranges" {
  description = "IP publiques du poste ou des runners CI autorisées sur Key Vault (écriture des secrets)."
  type        = list(string)
  default     = []
}

# --- AKS ---

variable "kubernetes_version" {
  type    = string
  default = null
}

variable "aks_sku_tier" {
  type    = string
  default = "Free"
}

variable "aks_private_cluster_enabled" {
  type    = bool
  default = false
}

variable "aks_system_node_pool" {
  type = object({
    vm_size   = string
    min_count = number
    max_count = number
  })
}

variable "aks_apps_node_pool" {
  type = object({
    vm_size   = string
    min_count = number
    max_count = number
  })
}

# --- ACR ---

variable "acr_sku" {
  type    = string
  default = "Basic"
}

# --- Key Vault ---

variable "key_vault_soft_delete_retention_days" {
  type    = number
  default = 90
}

# --- PostgreSQL ---

variable "postgres_sku_name" {
  type    = string
  default = "B_Standard_B1ms"
}

variable "postgres_high_availability" {
  type    = bool
  default = false
}

variable "postgres_backup_retention_days" {
  type    = number
  default = 7
}

variable "postgres_geo_redundant_backup" {
  type    = bool
  default = false
}

variable "postgres_password_version" {
  description = "Incrémenter pour faire tourner le mot de passe admin (Postgres + secret Key Vault)."
  type        = number
  default     = 1
}

variable "postgres_entra_administrators" {
  type = map(object({
    object_id      = string
    principal_type = string
  }))
  default = {}
}
