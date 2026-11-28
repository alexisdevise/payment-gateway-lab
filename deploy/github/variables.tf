variable "owner" {
  description = "Propriétaire du dépôt (utilisateur ou organisation)."
  type        = string
}

variable "repository" {
  description = "Nom du dépôt."
  type        = string
}

variable "prod_reviewer_user_ids" {
  description = "Id numériques des utilisateurs relecteurs de l'environnement prod."
  type        = list(number)
  default     = []
}

variable "prod_reviewer_team_ids" {
  description = "Id numériques des équipes relectrices de l'environnement prod."
  type        = list(number)
  default     = []

  validation {
    condition     = length(var.prod_reviewer_team_ids) + length(var.prod_reviewer_user_ids) > 0
    error_message = "L'environnement prod doit avoir au moins un relecteur (utilisateur ou équipe)."
  }
}
