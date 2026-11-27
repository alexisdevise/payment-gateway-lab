# Environnements GitHub du workflow .github/workflows/terraform.yml, en code plutôt qu'en clics.
# Les protections ne valent que si elles sont réellement configurées : ce fichier les rend relisables et rejouables.
#   $env:GITHUB_TOKEN = "<token admin du dépôt>" ; terraform init ; terraform apply -var="repository=payment-gateway-lab" ...
# State local volontairement (configuration du dépôt, sans secret). Ne s'applique qu'à un dépôt d'organisation
# pour les relecteurs obligatoires d'un dépôt privé (plan GitHub Team / Enterprise).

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
  owner = var.owner # token : variable d'environnement GITHUB_TOKEN
}

locals {
  # Tous les environnements : déploiement depuis main uniquement. Seul "prod" exige une approbation.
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

  prevent_self_review = each.value.reviewers  # celui qui a poussé ne peut pas approuver son propre déploiement
  can_admins_bypass   = !each.value.reviewers # un admin du repo ne contourne pas les relecteurs de prod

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
