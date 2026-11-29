terraform {
  required_version = ">= 1.11"

  # No provider block: a stack called as a module inherits the provider of the calling environment.
  required_providers {
    azurerm = {
      source  = "hashicorp/azurerm"
      version = "~> 4.45" # >= 4.45.0: network_profile.advanced_networking (ACNS) in the AKS module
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
}
