variable "name" {
  type = string

  validation {
    condition     = can(regex("^[a-zA-Z0-9]{5,50}$", var.name))
    error_message = "ACR name: 5 to 50 alphanumeric characters, no hyphen."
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
    error_message = "sku: Basic, Standard or Premium."
  }
}

variable "public_network_access_enabled" {
  description = "Ignored outside Premium (always public)."
  type        = bool
  default     = true
}

variable "pull_principal_ids" {
  description = "Principals allowed to pull images (logical key => object id), e.g. the AKS kubelet identity."
  type        = map(string)
  default     = {}
}

variable "private_endpoint" {
  description = "Private Endpoint (Premium only). null = no Private Endpoint."
  type = object({
    subnet_id           = string
    private_dns_zone_id = string
  })
  default = null

  validation {
    condition     = var.private_endpoint == null || var.sku == "Premium"
    error_message = "An ACR Private Endpoint requires the Premium SKU."
  }
}

variable "tags" {
  type    = map(string)
  default = {}
}
