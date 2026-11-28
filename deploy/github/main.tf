# GitHub environments for the .github/workflows/terraform.yml workflow, as code rather than clicks.
# Protections only count if they are really configured: this file makes them reviewable and replayable.
#   $env:GITHUB_TOKEN = "<repository admin token>" ; terraform init ; terraform apply -var="repository=payment-gateway-lab" ...
# Local state on purpose (repository settings, no secret). Required reviewers on a private repository need an
# organization repository (GitHub Team / Enterprise plan).

terraform {
  required_version = ">= 1.11"
  required_providers {
    github = {
      source  = "integrations/github"
      version = "~> 6.6"
    }
  }
}

provider "github" {
  owner = var.owner # token: GITHUB_TOKEN environment variable
}

locals {
  # All environments: deploy from main only. Only "prod" requires an approval.
  environments = {
    "dev-plan"  = { reviewers = false }
    "dev"       = { reviewers = false }
    "prod-plan" = { reviewers = false }
    "prod"      = { reviewers = true }
  }
}

resource "github_repository_environment" "this" {
  for_each = local.environments

  repository  = var.repository
  environment = each.key

  prevent_self_review = each.value.reviewers  # the pusher cannot approve their own deployment
  can_admins_bypass   = !each.value.reviewers # a repository admin cannot bypass the prod reviewers

  dynamic "reviewers" {
    for_each = each.value.reviewers ? [1] : []
    content {
      users = var.prod_reviewer_user_ids
      teams = var.prod_reviewer_team_ids
    }
  }

  deployment_branch_policy {
    protected_branches     = false
    custom_branch_policies = true
  }
}

resource "github_repository_environment_deployment_policy" "main_only" {
  for_each = local.environments

  repository     = var.repository
  environment    = github_repository_environment.this[each.key].environment
  branch_pattern = "main"
}
