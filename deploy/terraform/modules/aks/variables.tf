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
  description = "Node subnet, already associated with the NAT Gateway."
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
    error_message = "sku_tier: Free, Standard or Premium."
  }
}

variable "private_cluster_enabled" {
  type    = bool
  default = false
}

variable "run_command_enabled" {
  description = "az aks command invoke. false in prod (it would bypass the private cluster)."
  type        = bool
  default     = true
}

variable "api_server_authorized_ip_ranges" {
  description = "IPs allowed on the API server of a public cluster (workstation, runners). Ignored for a private cluster."
  type        = list(string)
  default     = []

  validation {
    condition     = var.private_cluster_enabled || length(var.api_server_authorized_ip_ranges) > 0
    error_message = "Public cluster: api_server_authorized_ip_ranges must not be empty (otherwise the API server is open to the Internet)."
  }
  # A prefix that is too wide means no filter (0.0.0.0/0, but also 0.0.0.0/1, ::/0...): IPv4 < /8 and IPv6 < /32
  # are rejected. A single IP (no "/") is accepted if well formed.
  validation {
    condition = alltrue([
      for c in var.api_server_authorized_ip_ranges : strcontains(c, "/")
      ? can(cidrhost(c, 0)) && try(tonumber(split("/", c)[1]), -1) >= (strcontains(c, ":") ? 32 : 8)
      : can(cidrhost("${c}/${strcontains(c, ":") ? 128 : 32}", 0))
    ])
    error_message = "IP range rejected: malformed CIDR, or prefix too wide (IPv4 < /8, IPv6 < /32)."
  }
}

variable "advanced_networking_security_enabled" {
  description = "ACNS security: FQDN filtering of outbound traffic (CiliumNetworkPolicy toFQDNs). Paid, requires Cilium."
  type        = bool
  default     = false
}

variable "zones" {
  description = "Availability zones of the nodes. Empty = non-zonal (regions without zones, or lab)."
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
    error_message = "apps_node_pool: min_count must be <= max_count."
  }
}

variable "pod_cidr" {
  description = "Pod CIDR (overlay): must overlap neither the VNet nor the peered networks."
  type        = string
  default     = "10.244.0.0/16"
}

variable "service_cidr" {
  type    = string
  default = "10.240.0.0/16"
}

variable "dns_service_ip" {
  description = "CoreDNS IP, within service_cidr."
  type        = string
  default     = "10.240.0.10"
}

variable "tags" {
  type    = map(string)
  default = {}
}
