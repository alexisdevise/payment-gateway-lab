variable "name" {
  description = "Common naming suffix, e.g. payment-dev-frc."
  type        = string
}

variable "resource_group_name" {
  type = string
}

variable "location" {
  type = string
}

variable "address_space" {
  description = "VNet address spaces. Must not overlap the hub or the AKS pod/service CIDR."
  type        = list(string)
}

variable "subnets" {
  description = "Subnets, indexed by a stable key (aks, postgres, pe...)."
  type = map(object({
    address_prefixes                  = list(string)
    private_endpoint_network_policies = optional(string, "Disabled")
    # null = no NSG. Otherwise, rules of the NSG associated with the subnet (end with an explicit Deny).
    nsg_rules = optional(list(object({
      name                       = string
      priority                   = number
      direction                  = optional(string, "Inbound")
      access                     = string
      protocol                   = string
      source_address_prefixes    = list(string)
      destination_port_ranges    = list(string)
      destination_address_prefix = optional(string, "*")
    })))
    delegation = optional(object({
      name    = string
      service = string
      actions = list(string)
    }))
  }))

  validation {
    condition = alltrue(flatten([
      for s in values(var.subnets) : [
        for r in coalesce(s.nsg_rules, []) : r.priority >= 100 && r.priority <= 4096 && length(r.source_address_prefixes) > 0 && length(r.destination_port_ranges) > 0
      ]
    ]))
    error_message = "NSG rule: priority between 100 and 4096, at least one source and one port."
  }
}

variable "nat_subnet_keys" {
  description = "Keys of the subnets whose egress goes through the NAT Gateway."
  type        = list(string)
  default     = []

  validation {
    # A validation can reference another variable since Terraform 1.9.
    condition     = alltrue([for k in var.nat_subnet_keys : contains(keys(var.subnets), k)])
    error_message = "Every key of nat_subnet_keys must exist in subnets."
  }
}

variable "nat_zones" {
  description = "Availability zone(s) of the public IP and the NAT Gateway. Empty = non-zonal."
  type        = list(string)
  default     = []
}

variable "private_dns_zones" {
  description = "Private DNS zones to create and link to the VNet: logical key => zone name."
  type        = map(string)
  default     = {}
}

variable "tags" {
  type    = map(string)
  default = {}
}
