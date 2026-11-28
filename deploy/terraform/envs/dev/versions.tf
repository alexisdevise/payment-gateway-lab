terraform {
  # 1.11 : attributs write-only + ressources éphémères (mot de passe DB jamais dans le state).
  required_version = ">= 1.11"

  required_providers {
    azurerm = {
      source  = "hashicorp/azurerm"
      version = "~> 5.15" # ~> : accepte les 4.x >= 4.45 (ACNS du module AKS), refuse une 5.0 (changements cassants)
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
  # Le fichier .terraform.lock.hcl (versions exactes + hash des providers) est commité : même provider partout.
}
