# Bootstrap: the storage account that holds the Terraform state of every environment.
#
# Chicken-and-egg: this state cannot be stored in the account it creates, so it stays LOCAL (small, no secret, run
# once per subscription). Common alternatives: create the account with an az CLI script, or leave it to the
# platform team (landing zone).
#
# Required rights: Owner (or Contributor + User Access Administrator) on the subscription, since it sets a
# management lock and role assignments.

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
  # The provider talks to blobs through Entra ID (no account key): mandatory since the keys are disabled.
  storage_use_azuread = true
  # subscription_id: ARM_SUBSCRIPTION_ID environment variable (never hard-coded).
}

data "azurerm_client_config" "current" {}

# Storage account names are globally unique in Azure (3-24 characters, lower case and digits): random suffix.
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
  account_replication_type = "ZRS" # the state survives the loss of a zone

  min_tls_version                 = "TLS1_2"
  https_traffic_only_enabled      = true
  allow_nested_items_to_be_public = false
  shared_access_key_enabled       = false # Entra ID + RBAC only: no key to leak from a pipeline

  blob_properties {
    versioning_enabled = true # each state write keeps the previous version, so it can be rolled back
    delete_retention_policy {
      days = 30
    }
    container_delete_retention_policy {
      days = 30
    }
  }

  tags = var.tags

  lifecycle {
    prevent_destroy = true # losing the state = Terraform "forgets" the whole infrastructure
  }
}

# prevent_destroy only protects against Terraform. The lock also protects against the portal, az CLI or a script:
# even an Owner must remove the lock before deleting the account.
resource "azurerm_management_lock" "tfstate" {
  name       = "lock-tfstate-cannot-delete"
  scope      = azurerm_storage_account.tfstate.id
  lock_level = "CanNotDelete"
  # Kept as applied: changing `notes` forces a replacement, which leaves the state account briefly unlocked.
  notes = "State Terraform de tous les environnements : ne pas supprimer."
}

# One container per environment: RBAC is granted per container, so the dev identity cannot read the prod state.
resource "azurerm_storage_container" "tfstate" {
  for_each = toset(var.environments)

  name                  = "tfstate-${each.key}"
  storage_account_id    = azurerm_storage_account.tfstate.id
  container_access_type = "private"
}

# Whoever runs the bootstrap (human or pipeline) must be able to read / write every environment's state.
# The state lock is a blob "lease" taken by the azurerm backend during plan / apply.
resource "azurerm_role_assignment" "bootstrap_writer" {
  scope                = azurerm_storage_account.tfstate.id
  role_definition_name = "Storage Blob Data Contributor"
  principal_id         = data.azurerm_client_config.current.object_id
}

# CI identity rights, limited to the container of THEIR environment (see the README for the list of identities).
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
