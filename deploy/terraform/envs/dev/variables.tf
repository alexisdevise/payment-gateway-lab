# Only the values that change from one person / run to another stay variables.

variable "deployer_ip_ranges" {
  description = "Public IPs of the workstation or CI runners allowed on Key Vault, e.g. [\"203.0.113.10/32\"]."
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

variable "aks_api_server_authorized_ip_ranges" {
  description = "IPs allowed on the dev AKS API server (workstation, runners), e.g. [\"203.0.113.10/32\"]. Required."
  type        = list(string)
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

  validation {
    condition     = length(var.aks_api_server_authorized_ip_ranges) > 0
    error_message = "Dev: public cluster, at least one IP allowed on the API server is required."
  }
}

variable "postgres_password_version" {
  description = "Increment to rotate the Postgres admin password."
  type        = number
  default     = 1
}

variable "key_vault_secrets_officer_principal_id" {
  description = "Object id of this environment's apply identity (CI: TF_VAR_key_vault_secrets_officer_principal_id)."
  type        = string
}

variable "aks_cluster_admin_group_object_id" {
  description = "Platform Entra group, AKS cluster administrator (CI: TF_VAR_aks_cluster_admin_group_object_id)."
  type        = string
}

variable "aks_namespace_deployer_principal_id" {
  description = "CI identity that deploys the chart, admin of the payment namespace only (CI: TF_VAR_aks_namespace_deployer_principal_id)."
  type        = string
}

variable "postgres_entra_admin_group" {
  description = "Postgres Entra administrator group: { display_name, object_id } (CI: TF_VAR_postgres_entra_admin_group, JSON)."
  type = object({
    display_name = string
    object_id    = string
  })
}
