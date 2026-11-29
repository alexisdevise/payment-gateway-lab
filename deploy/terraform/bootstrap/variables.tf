variable "location" {
  description = "Azure region of the state storage account."
  type        = string
  default     = "francecentral"
}

variable "location_short" {
  description = "Region abbreviation used in names (CAF convention)."
  type        = string
  default     = "frc"

  validation {
    condition     = can(regex("^[a-z]{2,4}$", var.location_short))
    error_message = "location_short: 2 to 4 lowercase letters (the storage account name is limited to 24 characters)."
  }
}

variable "environments" {
  description = "Environments: one tfstate-<env> container each."
  type        = list(string)
  default     = ["dev", "prod"]
}

variable "state_writers" {
  description = "Object ids of the apply identities, per environment (Storage Blob Data Contributor on its container)."
  type        = map(list(string))
  default     = {}

  validation {
    condition     = alltrue([for env in keys(var.state_writers) : contains(var.environments, env)])
    error_message = "state_writers: every key must be an environment of var.environments."
  }
}

variable "state_readers" {
  description = "Object ids of the plan identities, per environment (Storage Blob Data Reader on its container)."
  type        = map(list(string))
  default     = {}

  validation {
    condition     = alltrue([for env in keys(var.state_readers) : contains(var.environments, env)])
    error_message = "state_readers: every key must be an environment of var.environments."
  }
}

variable "tags" {
  description = "Tags applied to all resources."
  type        = map(string)
  default = {
    workload   = "terraform-state"
    managed_by = "terraform"
  }
}
