variable "name" {
  description = "Suffixe de nommage commun, ex. payment-dev-frc."
  type        = string
}

variable "resource_group_name" {
  type = string
}

variable "location" {
  type = string
}

variable "address_space" {
  description = "Plages d'adresses du VNet. Ne doit pas chevaucher le hub ni le pod/service CIDR d'AKS."
  type        = list(string)
}

variable "subnets" {
  description = "Sous-réseaux, indexés par une clé stable (aks, postgres, pe...)."
  type = map(object({
    address_prefixes                  = list(string)
    private_endpoint_network_policies = optional(string, "Disabled")
    delegation = optional(object({
      name    = string
      service = string
      actions = list(string)
    }))
  }))
}

variable "nat_subnet_keys" {
  description = "Clés des sous-réseaux dont l'egress passe par la NAT Gateway."
  type        = list(string)
  default     = []

  validation {
    # Une validation peut référencer une autre variable depuis Terraform 1.9.
    condition     = alltrue([for k in var.nat_subnet_keys : contains(keys(var.subnets), k)])
    error_message = "Chaque clé de nat_subnet_keys doit exister dans subnets."
  }
}

variable "nat_zones" {
  description = "Zone(s) de disponibilité de l'IP publique et de la NAT Gateway. Vide = non zonal."
  type        = list(string)
  default     = []
}

variable "private_dns_zones" {
  description = "Zones DNS privées à créer et lier au VNet : clé logique => nom de zone."
  type        = map(string)
  default     = {}
}

variable "tags" {
  type    = map(string)
  default = {}
}
