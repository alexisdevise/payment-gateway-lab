variable "name" {
  type = string

  validation {
    condition     = can(regex("^[a-zA-Z0-9]{5,50}$", var.name))
    error_message = "Nom d'ACR : 5 à 50 caractères alphanumériques, sans tiret."
  }
}

variable "resource_group_name" {
  type = string
}

variable "location" {
  type = string
}

variable "log_analytics_workspace_id" {
  type = string
}

variable "sku" {
  type    = string
  default = "Basic"

  validation {
    condition     = contains(["Basic", "Standard", "Premium"], var.sku)
    error_message = "sku : Basic, Standard ou Premium."
  }
}

variable "public_network_access_enabled" {
  description = "Ignoré hors Premium (toujours public)."
  type        = bool
  default     = true
}

variable "pull_principal_ids" {
  description = "Principals autorisés à tirer les images (clé logique => object id), ex. l'identité kubelet d'AKS."
  type        = map(string)
  default     = {}
}

variable "private_endpoint" {
  description = "Private Endpoint (Premium uniquement). null = pas de Private Endpoint."
  type = object({
    subnet_id           = string
    private_dns_zone_id = string
  })
  default = null

  validation {
    condition     = var.private_endpoint == null || var.sku == "Premium"
    error_message = "Un Private Endpoint ACR exige le SKU Premium."
  }
}

variable "tags" {
  type    = map(string)
  default = {}
}
