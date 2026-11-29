terraform {
  # 1.11: write-only attributes + ephemeral resources (the DB password never reaches the state).
  required_version = ">= 1.11"

  required_providers {
    azurerm = {
      source  = "hashicorp/azurerm"
      version = "~> 4.45" # ~>: accepts 4.x >= 4.45 (ACNS in the AKS module), rejects 5.0 (breaking changes)
    }
    random = {
      source  = "hashicorp/random"
      version = "~> 3.7"
    }
    time = {
      source  = "hashicorp/time"
      version = "~> 0.13"
    }
  }
  # .terraform.lock.hcl (exact versions + provider hashes) is committed: same provider everywhere.
}
