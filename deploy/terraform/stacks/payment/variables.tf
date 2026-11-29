variable "workload" {
  type    = string
  default = "payment"
}

variable "environment" {
  type = string

  validation {
    condition     = contains(["dev", "staging", "prod"], var.environment)
    error_message = "environment: dev, staging or prod."
  }
}

variable "location" {
  type    = string
  default = "francecentral"
}

variable "location_short" {
  type    = string
  default = "frc"
}

variable "zones" {
  description = "Availability zones used (AKS, NAT, Postgres). [] = non-zonal."
  type        = list(string)
  default     = []
}

variable "tags" {
  type    = map(string)
  default = {}
}

variable "log_retention_days" {
  description = "Interactive (queryable) retention of Log Analytics."
  type        = number
  default     = 30
}

variable "log_total_retention_days" {
  description = "Total retention of the audit logs (interactive + archive)."
  type        = number
  default     = 90

  validation {
    condition     = var.log_total_retention_days >= var.log_retention_days
    error_message = "log_total_retention_days must be >= log_retention_days."
  }
}

# --- Network ---

variable "vnet_cidr" {
  description = "VNet CIDR (/16 expected: subnets are carved with cidrsubnet)."
  type        = string
  default     = "10.20.0.0/16"

  validation {
    condition     = can(cidrhost(var.vnet_cidr, 0)) && endswith(var.vnet_cidr, "/16")
    error_message = "vnet_cidr: a valid /16 CIDR."
  }
}

variable "private_endpoint_allowed_cidrs" {
  description = "CIDRs allowed on 443 to snet-pe in addition to the AKS nodes (self-hosted CI runners)."
  type        = list(string)
  default     = []
  # A prefix that is too wide means no filter (0.0.0.0/0, but also 0.0.0.0/1, ::/0...): IPv4 < /8 and IPv6 < /32
  # are rejected. A single IP (no "/") is accepted if well formed.
  validation {
    condition = alltrue([
      for c in var.private_endpoint_allowed_cidrs : strcontains(c, "/")
      ? can(cidrhost(c, 0)) && try(tonumber(split("/", c)[1]), -1) >= (strcontains(c, ":") ? 32 : 8)
      : can(cidrhost("${c}/${strcontains(c, ":") ? 128 : 32}", 0))
    ])
    error_message = "IP range rejected: malformed CIDR, or prefix too wide (IPv4 < /8, IPv6 < /32)."
  }
}

variable "deployer_ip_ranges" {
  description = "Public IPs of the workstation or CI runners allowed on Key Vault (writing secrets)."
  type        = list(string)
  default     = []
  # A prefix that is too wide means no filter (0.0.0.0/0, but also 0.0.0.0/1, ::/0...): IPv4 < /8 and IPv6 < /32
  # are rejected. A single IP (no "/") is accepted if well formed.
  validation {
    condition = alltrue([
      for c in var.deployer_ip_ranges : strcontains(c, "/")
      ? can(cidrhost(c, 0)) && try(tonumber(split("/", c)[1]), -1) >= (strcontains(c, ":") ? 32 : 8)
      : can(cidrhost("${c}/${strcontains(c, ":") ? 128 : 32}", 0))
    ])
    error_message = "IP range rejected: malformed CIDR, or prefix too wide (IPv4 < /8, IPv6 < /32)."
  }
}

# --- AKS ---

variable "kubernetes_version" {
  type    = string
  default = null
}

# Kubernetes API access (Azure RBAC for Kubernetes, no local account): two principals only.
variable "aks_cluster_admin_group_object_id" {
  description = "Platform Entra group: \"Azure Kubernetes Service RBAC Cluster Admin\" (cluster objects: admission policies, ESO, CRDs)."
  type        = string

  validation {
    condition     = can(regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$", var.aks_cluster_admin_group_object_id))
    error_message = "aks_cluster_admin_group_object_id: an Entra object id (UUID)."
  }
}

variable "aks_namespace_deployer_principal_id" {
  description = "CI identity that deploys the chart (helm upgrade): \"Azure Kubernetes Service RBAC Admin\" on the payment namespace ONLY."
  type        = string

  validation {
    condition     = can(regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$", var.aks_namespace_deployer_principal_id))
    error_message = "aks_namespace_deployer_principal_id: an Entra object id (UUID)."
  }

  # The namespace deployer must not also be cluster admin: it could remove the ValidatingAdmissionPolicy that
  # protects the External Secrets ServiceAccounts.
  validation {
    condition     = var.aks_namespace_deployer_principal_id != var.aks_cluster_admin_group_object_id
    error_message = "aks_namespace_deployer_principal_id must differ from aks_cluster_admin_group_object_id."
  }
}

variable "aks_sku_tier" {
  type    = string
  default = "Free"
}

variable "aks_private_cluster_enabled" {
  type    = bool
  default = false
}

variable "aks_api_server_authorized_ip_ranges" {
  description = "IPs allowed on the API server when the cluster is public (dev)."
  type        = list(string)
  default     = []
  # A prefix that is too wide means no filter (0.0.0.0/0, but also 0.0.0.0/1, ::/0...): IPv4 < /8 and IPv6 < /32
  # are rejected. A single IP (no "/") is accepted if well formed.
  validation {
    condition = alltrue([
      for c in var.aks_api_server_authorized_ip_ranges : strcontains(c, "/")
      ? can(cidrhost(c, 0)) && try(tonumber(split("/", c)[1]), -1) >= (strcontains(c, ":") ? 32 : 8)
      : can(cidrhost("${c}/${strcontains(c, ":") ? 128 : 32}", 0))
    ])
    error_message = "IP range rejected: malformed CIDR, or prefix too wide (IPv4 < /8, IPv6 < /32)."
  }
}

variable "aks_fqdn_filtering_enabled" {
  description = "ACNS security (paid): FQDN filtering of outbound HTTPS to the PSPs only (the chart's CiliumNetworkPolicy)."
  type        = bool
  default     = false
}

variable "aks_system_node_pool" {
  type = object({
    vm_size   = string
    min_count = number
    max_count = number
  })
}

variable "aks_apps_node_pool" {
  type = object({
    vm_size   = string
    min_count = number
    max_count = number
  })
}

# --- ACR ---

variable "acr_sku" {
  type    = string
  default = "Basic"
}

variable "acr_public_network_access_enabled" {
  description = "false only with Premium, and when the pipeline that pushes the images is inside the VNet."
  type        = bool
  default     = true
}

# --- Key Vault ---

variable "key_vault_soft_delete_retention_days" {
  type    = number
  default = 90
}

variable "key_vault_network_default_action" {
  description = "Allow (dev: protected by Entra ID + RBAC, hosted runners) or Deny (prod)."
  type        = string
  default     = "Deny"
}

variable "key_vault_secrets_officer_principal_id" {
  description = "Object id of the identity that writes PG-ADMIN-PASSWORD (the environment's apply identity)."
  type        = string

  validation {
    condition     = can(regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$", var.key_vault_secrets_officer_principal_id))
    error_message = "key_vault_secrets_officer_principal_id: an Entra object id (UUID)."
  }
}

variable "key_vault_public_network_access_enabled" {
  description = "Public access filtered by deployer_ip_ranges. false when the Terraform runners are inside the VNet."
  type        = bool
  default     = true
}

# --- PostgreSQL ---

variable "postgres_sku_name" {
  type    = string
  default = "B_Standard_B1ms"
}

variable "postgres_high_availability" {
  type    = bool
  default = false
}

variable "postgres_backup_retention_days" {
  type    = number
  default = 7
}

variable "postgres_geo_redundant_backup" {
  type    = bool
  default = false
}

variable "postgres_password_version" {
  description = "Increment to rotate the admin password (Postgres + Key Vault secret)."
  type        = number
  default     = 1
}

variable "db_passwordless" {
  description = "true: the app connects to Postgres with an Entra token (identity id-...-app), without DB-PASSWORD."
  type        = bool
  default     = true
}

variable "postgres_entra_administrators" {
  description = <<-EOT
    Entra administrators of the server: display name => { object_id, principal_type }. The envs pass ONE group
    (DBA / platform team): it runs sql/002-app-entra-principal.sql. Never the app identity nor the ESO identity
    (identity postconditions).
  EOT
  type = map(object({
    object_id      = string
    principal_type = string
  }))
  default = {}

  validation {
    condition = alltrue([
      for a in values(var.postgres_entra_administrators) :
      can(regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$", a.object_id))
      && contains(["User", "Group", "ServicePrincipal"], a.principal_type)
    ])
    error_message = "postgres_entra_administrators: object_id = Entra UUID, principal_type = User, Group or ServicePrincipal."
  }

  # Without an Entra admin, nobody can create the Postgres role of the app identity.
  validation {
    condition     = !var.db_passwordless || length(var.postgres_entra_administrators) > 0
    error_message = "db_passwordless requires at least one Postgres Entra administrator (postgres_entra_administrators)."
  }
}
