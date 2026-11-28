# Seules les valeurs qui varient d'une personne / d'une exécution à l'autre restent des variables.

variable "deployer_ip_ranges" {
  description = "IP publiques du poste ou des runners CI autorisées sur Key Vault, ex. [\"203.0.113.10/32\"]."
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

variable "aks_api_server_authorized_ip_ranges" {
  description = "IP autorisées sur l'API server AKS de dev (poste, runners), ex. [\"203.0.113.10/32\"]. Obligatoire."
  type        = list(string)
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

  validation {
    condition     = length(var.aks_api_server_authorized_ip_ranges) > 0
    error_message = "Dev : cluster public, au moins une IP autorisée sur l'API server est obligatoire."
  }
}

variable "postgres_password_version" {
  description = "Incrémenter pour faire tourner le mot de passe admin Postgres."
  type        = number
  default     = 1
}

variable "key_vault_secrets_officer_principal_id" {
  description = "Object id de l'identité d'apply de cet environnement (CI : TF_VAR_key_vault_secrets_officer_principal_id)."
  type        = string
}

variable "aks_cluster_admin_group_object_id" {
  description = "Groupe Entra plateforme, administrateur du cluster AKS (CI : TF_VAR_aks_cluster_admin_group_object_id)."
  type        = string
}

variable "aks_namespace_deployer_principal_id" {
  description = "Identité CI qui déploie le chart, admin du seul namespace payment (CI : TF_VAR_aks_namespace_deployer_principal_id)."
  type        = string
}

variable "postgres_entra_admin_group" {
  description = "Groupe Entra administrateur de Postgres : { display_name, object_id } (CI : TF_VAR_postgres_entra_admin_group, JSON)."
  type = object({
    display_name = string
    object_id    = string
  })
}
