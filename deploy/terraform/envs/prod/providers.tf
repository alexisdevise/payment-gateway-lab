provider "azurerm" {
  # subscription_id: ARM_SUBSCRIPTION_ID. Auth: az login locally, OIDC (federated identity) in CI.
  storage_use_azuread = true

  features {
    resource_group {
      # Refuse to delete a resource group that still holds resources created outside Terraform.
      prevent_deletion_if_contains_resources = true
    }
    key_vault {
      # Purge protection is on: do not try to purge, the vault stays recoverable during retention.
      purge_soft_delete_on_destroy = false
    }
  }
}
