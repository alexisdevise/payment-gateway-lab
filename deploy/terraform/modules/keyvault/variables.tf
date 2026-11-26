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

variable "allowed_ip_ranges" {
  description = "IP/CIDR autorisées sur l'accès public (poste du déployeur, runners CI)."
  type        = list(string)
  default     = []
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
