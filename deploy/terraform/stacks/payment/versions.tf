terraform {
  required_version = ">= 1.11"

  # Pas de bloc provider ici : une stack appelée comme module hérite du provider de l'environnement appelant.
  required_providers {
    azurerm = {
      source  = "hashicorp/azurerm"
      version = "~> 4.45" # >= 4.45.0 : network_profile.advanced_networking (ACNS) du module AKS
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
