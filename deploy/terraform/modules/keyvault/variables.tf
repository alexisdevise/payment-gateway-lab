variable "name" {
  type = string

  validation {
    condition     = can(regex("^[a-zA-Z][a-zA-Z0-9-]{1,22}[a-zA-Z0-9]$", var.name))
    error_message = "Nom de Key Vault : 3 à 24 caractères, lettres, chiffres et tirets."
  }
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

variable "soft_delete_retention_days" {
  type    = number
  default = 90

  validation {
    condition     = var.soft_delete_retention_days >= 7 && var.soft_delete_retention_days <= 90
    error_message = "soft_delete_retention_days : entre 7 et 90."
  }
}

variable "public_network_access_enabled" {
  type    = bool
  default = true
}

variable "network_default_action" {
  description = "Action par défaut du pare-feu du coffre : Allow (dev, protégé par RBAC) ou Deny (prod)."
  type        = string
  default     = "Deny"

  validation {
    condition     = contains(["Allow", "Deny"], var.network_default_action)
    error_message = "network_default_action : Allow ou Deny."
  }
}

variable "log_analytics_workspace_id" {
  description = "Destination des journaux d'audit du coffre."
  type        = string
}

variable "allowed_ip_ranges" {
  description = "IP/CIDR autorisées sur l'accès public (poste du déployeur, runners CI)."
  type        = list(string)
  default     = []
  # Préfixe trop large = pas de filtre (0.0.0.0/0, mais aussi 0.0.0.0/1, ::/0...) : IPv4 < /8 et IPv6 < /32
  # refusés. Une IP seule (sans "/") est acceptée si elle est bien formée.
  validation {
    condition = alltrue([
      for c in var.allowed_ip_ranges : strcontains(c, "/")
      ? can(cidrhost(c, 0)) && try(tonumber(split("/", c)[1]), -1) >= (strcontains(c, ":") ? 32 : 8)
      : can(cidrhost("${c}/${strcontains(c, ":") ? 128 : 32}", 0))
    ])
    error_message = "Plage IP refusée : CIDR mal formé, ou préfixe trop large (IPv4 < /8, IPv6 < /32)."
  }
}

variable "role_assignments" {
  description = "Rôles sur le coffre, par clé logique stable."
  type = map(object({
    role         = string
    principal_id = string
  }))
  default = {}
}

variable "private_endpoint" {
  type = object({
    subnet_id           = string
    private_dns_zone_id = string
  })
  default = null
}

variable "tags" {
  type    = map(string)
  default = {}
}
