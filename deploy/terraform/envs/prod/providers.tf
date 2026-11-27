provider "azurerm" {
  # subscription_id : ARM_SUBSCRIPTION_ID. Authentification : az login en local, OIDC (identité fédérée) en CI.
  storage_use_azuread = true

  features {
    resource_group {
      # Refuse de supprimer un resource group qui contient encore des ressources créées hors Terraform.
      prevent_deletion_if_contains_resources = true
    }
    key_vault {
      # Purge protection activée : on ne tente pas de purger, le coffre reste récupérable pendant la rétention.
      purge_soft_delete_on_destroy = false
    }
  }
}
