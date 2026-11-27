variable "location" {
  description = "Région Azure du compte de stockage du state."
  type        = string
  default     = "francecentral"
}

variable "location_short" {
  description = "Abréviation de la région, utilisée dans les noms (convention CAF)."
  type        = string
  default     = "frc"

  validation {
    condition     = can(regex("^[a-z]{2,4}$", var.location_short))
    error_message = "location_short : 2 à 4 lettres minuscules (le nom du compte de stockage est limité à 24 caractères)."
  }
}

variable "environments" {
  description = "Environnements : un conteneur tfstate-<env> chacun."
  type        = list(string)
  default     = ["dev", "prod"]
}

variable "state_writers" {
  description = "Object id des identités d'apply, par environnement (Storage Blob Data Contributor sur son conteneur)."
  type        = map(list(string))
  default     = {}

  validation {
    condition     = alltrue([for env in keys(var.state_writers) : contains(var.environments, env)])
    error_message = "state_writers : chaque clé doit être un environnement de var.environments."
  }
}

variable "state_readers" {
  description = "Object id des identités de plan, par environnement (Storage Blob Data Reader sur son conteneur)."
  type        = map(list(string))
  default     = {}

  validation {
    condition     = alltrue([for env in keys(var.state_readers) : contains(var.environments, env)])
    error_message = "state_readers : chaque clé doit être un environnement de var.environments."
  }
}

variable "tags" {
  description = "Tags appliqués à toutes les ressources."
  type        = map(string)
  default = {
    workload   = "terraform-state"
    managed_by = "terraform"
  }
}
