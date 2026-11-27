# Seules les valeurs qui varient d'une personne / d'une exécution à l'autre restent des variables.

variable "deployer_ip_ranges" {
  description = "IP publiques du poste ou des runners CI autorisées sur Key Vault, ex. [\"203.0.113.10/32\"]."
  type        = list(string)
  default     = []
}

variable "runner_cidrs" {
  description = "CIDR des runners CI self-hosted (VNet appairé) autorisés vers les Private Endpoints."
  type        = list(string)
  default     = []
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
