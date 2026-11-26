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

variable "subnet_id" {
  description = "Sous-réseau des nodes, déjà associé à la NAT Gateway."
  type        = string
}

variable "log_analytics_workspace_id" {
  type = string
}

variable "kubernetes_version" {
  type    = string
  default = null
}

variable "sku_tier" {
  type    = string
  default = "Free"

  validation {
    condition     = contains(["Free", "Standard", "Premium"], var.sku_tier)
    error_message = "sku_tier : Free, Standard ou Premium."
  }
}

variable "private_cluster_enabled" {
  type    = bool
  default = false
}

variable "zones" {
  description = "Zones de disponibilité des nodes. Vide = non zonal (régions sans zones, ou lab)."
  type        = list(string)
  default     = []
}

variable "system_node_pool" {
  type = object({
    vm_size   = string
    min_count = number
    max_count = number
  })
}

variable "apps_node_pool" {
  type = object({
    vm_size   = string
    min_count = number
    max_count = number
  })

  validation {
    condition     = var.apps_node_pool.min_count <= var.apps_node_pool.max_count
    error_message = "apps_node_pool : min_count doit être <= max_count."
  }
}

variable "pod_cidr" {
  description = "CIDR des pods (overlay) : ne doit chevaucher ni le VNet ni les réseaux appairés."
  type        = string
  default     = "10.244.0.0/16"
}

variable "service_cidr" {
  type    = string
  default = "10.240.0.0/16"
}

variable "dns_service_ip" {
  description = "IP de CoreDNS, dans service_cidr."
  type        = string
  default     = "10.240.0.10"
}

variable "tags" {
  type    = map(string)
  default = {}
}
