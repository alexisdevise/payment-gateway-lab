variable "owner" {
  description = "Repository owner (user or organization)."
  type        = string
}

variable "repository" {
  description = "Repository name."
  type        = string
}

variable "prod_reviewer_user_ids" {
  description = "Numeric ids of the users who review the prod environment."
  type        = list(number)
  default     = []
}

variable "prod_reviewer_team_ids" {
  description = "Numeric ids of the teams who review the prod environment."
  type        = list(number)
  default     = []

  validation {
    condition     = length(var.prod_reviewer_team_ids) + length(var.prod_reviewer_user_ids) > 0
    error_message = "The prod environment needs at least one reviewer (user or team)."
  }
}
