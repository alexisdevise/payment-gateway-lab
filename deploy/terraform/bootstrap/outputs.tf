# Copy into envs/<env>/backend.hcl.
output "backend_config" {
  description = "azurerm backend settings, per environment."
  value = {
    for env, c in azurerm_storage_container.tfstate : env => {
      resource_group_name  = azurerm_resource_group.tfstate.name
      storage_account_name = azurerm_storage_account.tfstate.name
      container_name       = c.name
    }
  }
}
