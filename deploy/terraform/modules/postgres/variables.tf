variable "name" {
  type = string
}

variable "resource_group_name" {
  type = string
}

variable "location" {
  type = string
}

variable "tenant_id" {
  type = string
}

variable "log_analytics_workspace_id" {
  type = string
}

variable "postgres_version" {
  type    = string
  default = "16" # même version majeure qu'en local (postgres:16-alpine)
}

variable "sku_name" {
  description = "B_ = burstable (dev), GP_ = general purpose (prod), MO_ = memory optimized."
  type        = string
  default     = "B_Standard_B1ms"
}

variable "storage_mb" {
  type    = number
  default = 32768
}

variable "storage_tier" {
  type    = string
  default = "P4"
}

variable "zone" {
  type    = string
  default = null
}

variable "delegated_subnet_id" {
  type = string
}

variable "private_dns_zone_id" {
  description = "Zone DNS privée se terminant par .postgres.database.azure.com, déjà liée au VNet."
  type        = string
}

variable "backup_retention_days" {
  type    = number
  default = 7

  validation {
    condition     = var.backup_retention_days >= 7 && var.backup_retention_days <= 35
    error_message = "backup_retention_days : entre 7 et 35."
  }
}

variable "geo_redundant_backup_enabled" {
  type    = bool
  default = false
}

variable "high_availability" {
  description = "HA zonale. Non disponible avec un SKU burstable (B_)."
  type        = bool
  default     = false

  validation {
    condition     = !(var.high_availability && startswith(var.sku_name, "B_"))
    error_message = "La HA n'est pas disponible avec un SKU burstable (B_) : prendre un GP_ ou MO_."
  }
}

variable "administrator_login" {
  type    = string
  default = "pgadmin"
}

variable "administrator_password" {
  description = "Mot de passe admin, valeur éphémère : jamais stockée dans le state."
  type        = string
  sensitive   = true
  ephemeral   = true
}

variable "administrator_password_version" {
  description = "À incrémenter pour pousser un nouveau mot de passe (rotation)."
  type        = number
  default     = 1
}

variable "database_name" {
  type    = string
  default = "payment_db"
}

variable "entra_administrators" {
  description = "Administrateurs Entra ID : nom affiché => { object_id, principal_type (User, Group, ServicePrincipal) }."
  type = map(object({
    object_id      = string
    principal_type = string
  }))
  default = {}

  validation {
    condition = alltrue([
      for a in values(var.entra_administrators) :
      can(regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$", a.object_id))
      && contains(["User", "Group", "ServicePrincipal"], a.principal_type)
    ])
    error_message = "entra_administrators : object_id = UUID Entra, principal_type = User, Group ou ServicePrincipal."
  }
}

variable "tags" {
  type    = map(string)
  default = {}
}
