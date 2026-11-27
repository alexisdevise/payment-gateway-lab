# Bootstrap : le compte de stockage qui héberge le state Terraform de tous les environnements.
#
# Problème de l'œuf et de la poule : ce state-ci ne peut pas être stocké dans le compte qu'il crée.
# Il reste donc en LOCAL (petit, sans secret, une seule fois par souscription). Alternative courante : le créer
# par un script az CLI, ou le confier à l'équipe plateforme (landing zone).
#
# Droits nécessaires pour le lancer : Owner (ou Contributor + User Access Administrator) sur la souscription :
# il pose un verrou de gestion et des attributions de rôle.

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

# prevent_destroy ne protège que contre Terraform. Le verrou protège aussi contre le portail, az CLI, un script :
# même un Owner doit d'abord retirer le verrou pour supprimer le compte.
resource "azurerm_management_lock" "tfstate" {
  name       = "lock-tfstate-cannot-delete"
  scope      = azurerm_storage_account.tfstate.id
  lock_level = "CanNotDelete"
  notes      = "State Terraform de tous les environnements : ne pas supprimer."
}

# Un conteneur par environnement : les droits se donnent par conteneur, l'identité de dev ne lit pas le state prod.
resource "azurerm_storage_container" "tfstate" {
  for_each = toset(var.environments)

  name                  = "tfstate-${each.key}"
  storage_account_id    = azurerm_storage_account.tfstate.id
  container_access_type = "private"
}

# Celui qui lance le bootstrap (humain ou pipeline) doit pouvoir lire/écrire le state de tous les environnements.
# Le verrou du state = un « lease » posé sur le blob par le backend azurerm pendant plan/apply.
resource "azurerm_role_assignment" "bootstrap_writer" {
  scope                = azurerm_storage_account.tfstate.id
  role_definition_name = "Storage Blob Data Contributor"
  principal_id         = data.azurerm_client_config.current.object_id
}

# Droits des identités CI, limités au conteneur de LEUR environnement (voir le README pour la liste des identités).
locals {
  container_role_assignments = merge(
    { for pair in flatten([for env, ids in var.state_writers : [for id in ids : { env = env, id = id }]]) :
    "writer-${pair.env}-${pair.id}" => { env = pair.env, id = pair.id, role = "Storage Blob Data Contributor" } },
    { for pair in flatten([for env, ids in var.state_readers : [for id in ids : { env = env, id = id }]]) :
    "reader-${pair.env}-${pair.id}" => { env = pair.env, id = pair.id, role = "Storage Blob Data Reader" } },
  )
}

resource "azurerm_role_assignment" "container" {
  for_each = local.container_role_assignments

  scope                = azurerm_storage_container.tfstate[each.value.env].id
  role_definition_name = each.value.role
  principal_id         = each.value.id
}
