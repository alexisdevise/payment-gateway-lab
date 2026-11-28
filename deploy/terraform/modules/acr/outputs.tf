output "id" {
  value = azurerm_container_registry.this.id
}

output "name" {
  value = azurerm_container_registry.this.name
}

output "login_server" {
  description = "E.g. acrpaymentdevfrc.azurecr.io: image prefix in the Helm values."
  value       = azurerm_container_registry.this.login_server
}

output "sku" {
  value = azurerm_container_registry.this.sku
}
