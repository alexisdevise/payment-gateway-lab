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

variable "tags" {
  description = "Tags appliqués à toutes les ressources."
  type        = map(string)
  default = {
    workload   = "terraform-state"
    managed_by = "terraform"
  }
}
