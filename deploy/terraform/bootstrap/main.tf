# Bootstrap : le compte de stockage qui héberge le state Terraform de tous les environnements.
#
# Problème de l'œuf et de la poule : ce state-ci ne peut pas être stocké dans le compte qu'il crée.
# Il reste donc en LOCAL (petit, sans secret, une seule fois par souscription). Alternative courante : le créer
# par un script az CLI, ou le confier à l'équipe plateforme (landing zone).

terraform {
  required_version = ">= 1.11"
  required_providers {
    azurerm = {
      source  = "hashicorp/azurerm"
      version = "~> 4.40"
    }
    random = {
      source  = "hashicorp/random"
      version = "~> 3.7"
    }
  }
}

provider "azurerm" {
  features {}
  # Le provider parle aux blobs en Entra ID (pas de clé de compte) : obligatoire puisque les clés sont désactivées.
  storage_use_azuread = true
  # subscription_id : variable d'environnement ARM_SUBSCRIPTION_ID (jamais en dur dans le code).
}

data "azurerm_client_config" "current" {}

# Le nom d'un compte de stockage est global à Azure (3-24 caractères, minuscules et chiffres) : suffixe aléatoire.
resource "random_string" "suffix" {
  length  = 5
  upper   = false
  special = false
}

resource "azurerm_resource_group" "tfstate" {
  name     = "rg-tfstate-${var.location_short}"
  location = var.location
  tags     = var.tags
}

resource "azurerm_storage_account" "tfstate" {
  name                     = "sttfstate${var.location_short}${random_string.suffix.result}"
  resource_group_name      = azurerm_resource_group.tfstate.name
  location                 = azurerm_resource_group.tfstate.location
  account_tier             = "Standard"
  account_replication_type = "ZRS" # le state survit à la perte d'une zone

  min_tls_version                 = "TLS1_2"
  https_traffic_only_enabled      = true
  allow_nested_items_to_be_public = false
  shared_access_key_enabled       = false # accès uniquement via Entra ID + RBAC : pas de clé qui fuit dans un pipeline

  blob_properties {
    versioning_enabled = true # chaque écriture du state garde la version précédente : retour arrière possible
    delete_retention_policy {
      days = 30
    }
    container_delete_retention_policy {
      days = 30
    }
  }

  tags = var.tags

  lifecycle {
    prevent_destroy = true # perdre le state = Terraform « oublie » toute l'infra
  }
}

resource "azurerm_storage_container" "tfstate" {
  name                  = "tfstate"
  storage_account_id    = azurerm_storage_account.tfstate.id
  container_access_type = "private"
}

# Celui qui lance le bootstrap (humain ou pipeline) doit pouvoir lire/écrire le state.
# Le verrou du state = un « lease » posé sur le blob par le backend azurerm pendant plan/apply.
resource "azurerm_role_assignment" "state_writer" {
  scope                = azurerm_storage_account.tfstate.id
  role_definition_name = "Storage Blob Data Contributor"
  principal_id         = data.azurerm_client_config.current.object_id
}
