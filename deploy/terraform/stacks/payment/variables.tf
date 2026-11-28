variable "workload" {
  type    = string
  default = "payment"
}

variable "environment" {
  type = string

  validation {
    condition     = contains(["dev", "staging", "prod"], var.environment)
    error_message = "environment : dev, staging ou prod."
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
  description = "Zones de disponibilité utilisées (AKS, NAT, Postgres). [] = non zonal."
  type        = list(string)
  default     = []
}

variable "tags" {
  type    = map(string)
  default = {}
}

variable "log_retention_days" {
  description = "Rétention interactive (requêtable) de Log Analytics."
  type        = number
  default     = 30
}

variable "log_total_retention_days" {
  description = "Rétention totale des journaux d'audit (interactive + archive)."
  type        = number
  default     = 90

  validation {
    condition     = var.log_total_retention_days >= var.log_retention_days
    error_message = "log_total_retention_days doit être >= log_retention_days."
  }
}

# --- Réseau ---

variable "vnet_cidr" {
  description = "CIDR du VNet (/16 attendu : les sous-réseaux sont découpés avec cidrsubnet)."
  type        = string
  default     = "10.20.0.0/16"

  validation {
    condition     = can(cidrhost(var.vnet_cidr, 0)) && endswith(var.vnet_cidr, "/16")
    error_message = "vnet_cidr : un CIDR /16 valide."
  }
}

variable "private_endpoint_allowed_cidrs" {
  description = "CIDR autorisés en 443 sur snet-pe en plus des nodes AKS (runners CI self-hosted)."
  type        = list(string)
  default     = []
  # Préfixe trop large = pas de filtre (0.0.0.0/0, mais aussi 0.0.0.0/1, ::/0...) : IPv4 < /8 et IPv6 < /32
  # refusés. Une IP seule (sans "/") est acceptée si elle est bien formée.
  validation {
    condition = alltrue([
      for c in var.private_endpoint_allowed_cidrs : strcontains(c, "/")
      ? can(cidrhost(c, 0)) && try(tonumber(split("/", c)[1]), -1) >= (strcontains(c, ":") ? 32 : 8)
      : can(cidrhost("${c}/${strcontains(c, ":") ? 128 : 32}", 0))
    ])
    error_message = "Plage IP refusée : CIDR mal formé, ou préfixe trop large (IPv4 < /8, IPv6 < /32)."
  }
}

variable "deployer_ip_ranges" {
  description = "IP publiques du poste ou des runners CI autorisées sur Key Vault (écriture des secrets)."
  type        = list(string)
  default     = []
  # Préfixe trop large = pas de filtre (0.0.0.0/0, mais aussi 0.0.0.0/1, ::/0...) : IPv4 < /8 et IPv6 < /32
  # refusés. Une IP seule (sans "/") est acceptée si elle est bien formée.
  validation {
    condition = alltrue([
      for c in var.deployer_ip_ranges : strcontains(c, "/")
      ? can(cidrhost(c, 0)) && try(tonumber(split("/", c)[1]), -1) >= (strcontains(c, ":") ? 32 : 8)
      : can(cidrhost("${c}/${strcontains(c, ":") ? 128 : 32}", 0))
    ])
    error_message = "Plage IP refusée : CIDR mal formé, ou préfixe trop large (IPv4 < /8, IPv6 < /32)."
  }
}

# --- AKS ---

variable "kubernetes_version" {
  type    = string
  default = null
}

# Accès à l'API Kubernetes (Azure RBAC pour Kubernetes, aucun compte local) : deux principaux seulement.
variable "aks_cluster_admin_group_object_id" {
  description = "Groupe Entra plateforme : \"Azure Kubernetes Service RBAC Cluster Admin\" (objets cluster : politiques d'admission, ESO, CRD)."
  type        = string

  validation {
    condition     = can(regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$", var.aks_cluster_admin_group_object_id))
    error_message = "aks_cluster_admin_group_object_id : un object id Entra (UUID)."
  }
}

variable "aks_namespace_deployer_principal_id" {
  description = "Identité CI qui déploie le chart (helm upgrade) : \"Azure Kubernetes Service RBAC Admin\" sur le SEUL namespace payment."
  type        = string

  validation {
    condition     = can(regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$", var.aks_namespace_deployer_principal_id))
    error_message = "aks_namespace_deployer_principal_id : un object id Entra (UUID)."
  }

  # Le déployeur du namespace ne doit pas être aussi administrateur du cluster : il pourrait retirer la
  # ValidatingAdmissionPolicy qui protège les ServiceAccounts d'External Secrets.
  validation {
    condition     = var.aks_namespace_deployer_principal_id != var.aks_cluster_admin_group_object_id
    error_message = "aks_namespace_deployer_principal_id doit être distinct de aks_cluster_admin_group_object_id."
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
  description = "IP autorisées sur l'API server quand le cluster est public (dev)."
  type        = list(string)
  default     = []
  # Préfixe trop large = pas de filtre (0.0.0.0/0, mais aussi 0.0.0.0/1, ::/0...) : IPv4 < /8 et IPv6 < /32
  # refusés. Une IP seule (sans "/") est acceptée si elle est bien formée.
  validation {
    condition = alltrue([
      for c in var.aks_api_server_authorized_ip_ranges : strcontains(c, "/")
      ? can(cidrhost(c, 0)) && try(tonumber(split("/", c)[1]), -1) >= (strcontains(c, ":") ? 32 : 8)
      : can(cidrhost("${c}/${strcontains(c, ":") ? 128 : 32}", 0))
    ])
    error_message = "Plage IP refusée : CIDR mal formé, ou préfixe trop large (IPv4 < /8, IPv6 < /32)."
  }
}

variable "aks_fqdn_filtering_enabled" {
  description = "ACNS sécurité (payant) : filtrage FQDN du HTTPS sortant vers les seuls PSP (CiliumNetworkPolicy du chart)."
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
  description = "false seulement en Premium, et quand le pipeline qui pousse les images est dans le VNet."
  type        = bool
  default     = true
}

# --- Key Vault ---

variable "key_vault_soft_delete_retention_days" {
  type    = number
  default = 90
}

variable "key_vault_network_default_action" {
  description = "Allow (dev : protégé par Entra ID + RBAC, runners hébergés) ou Deny (prod)."
  type        = string
  default     = "Deny"
}

variable "key_vault_secrets_officer_principal_id" {
  description = "Object id de l'identité qui écrit PG-ADMIN-PASSWORD (l'identité d'apply de l'environnement)."
  type        = string

  validation {
    condition     = can(regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$", var.key_vault_secrets_officer_principal_id))
    error_message = "key_vault_secrets_officer_principal_id : un object id Entra (UUID)."
  }
}

variable "key_vault_public_network_access_enabled" {
  description = "Accès public filtré par deployer_ip_ranges. false quand les runners Terraform sont dans le VNet."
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
  description = "Incrémenter pour faire tourner le mot de passe admin (Postgres + secret Key Vault)."
  type        = number
  default     = 1
}

variable "db_passwordless" {
  description = "true : l'appli se connecte à Postgres avec un token Entra (identité id-...-app), sans DB-PASSWORD."
  type        = bool
  default     = true
}

variable "postgres_entra_administrators" {
  description = <<-EOT
    Administrateurs Entra du serveur : nom affiché => { object_id, principal_type }. Les envs passent UN groupe
    (équipe DBA / plateforme) : il exécute sql/002-app-entra-principal.sql. Jamais l'identité de l'appli ni celle
    d'ESO (postconditions des identités).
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
    error_message = "postgres_entra_administrators : object_id = UUID Entra, principal_type = User, Group ou ServicePrincipal."
  }

  # Sans administrateur Entra, personne ne peut créer le rôle Postgres de l'identité de l'appli.
  validation {
    condition     = !var.db_passwordless || length(var.postgres_entra_administrators) > 0
    error_message = "db_passwordless exige au moins un administrateur Entra de Postgres (postgres_entra_administrators)."
  }
}
