variable "name" {
  type = string

  validation {
    condition     = can(regex("^[a-zA-Z][a-zA-Z0-9-]{1,22}[a-zA-Z0-9]$", var.name))
    error_message = "Key Vault name: 3 to 24 characters, letters, digits and hyphens."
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
    error_message = "soft_delete_retention_days: between 7 and 90."
  }
}

variable "public_network_access_enabled" {
  type    = bool
  default = true
}

variable "network_default_action" {
  description = "Default action of the vault firewall: Allow (dev, protected by RBAC) or Deny (prod)."
  type        = string
  default     = "Deny"

  validation {
    condition     = contains(["Allow", "Deny"], var.network_default_action)
    error_message = "network_default_action: Allow or Deny."
  }
}

variable "log_analytics_workspace_id" {
  description = "Destination of the vault audit logs."
  type        = string
}

variable "allowed_ip_ranges" {
  description = "IPs/CIDRs allowed on public access (deployer workstation, CI runners)."
  type        = list(string)
  default     = []
  # A prefix that is too wide means no filter (0.0.0.0/0, but also 0.0.0.0/1, ::/0...): IPv4 < /8 and IPv6 < /32
  # are rejected. A single IP (no "/") is accepted if well formed.
  validation {
    condition = alltrue([
      for c in var.allowed_ip_ranges : strcontains(c, "/")
      ? can(cidrhost(c, 0)) && try(tonumber(split("/", c)[1]), -1) >= (strcontains(c, ":") ? 32 : 8)
      : can(cidrhost("${c}/${strcontains(c, ":") ? 128 : 32}", 0))
    ])
    error_message = "IP range rejected: malformed CIDR, or prefix too wide (IPv4 < /8, IPv6 < /32)."
  }
}

variable "role_assignments" {
  description = "Roles on the vault, by stable logical key."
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
