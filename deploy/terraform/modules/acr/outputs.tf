output "id" {
  value = azurerm_container_registry.this.id
}

output "login_server" {
  description = "Ex. acrpaymentdevfrc.azurecr.io : préfixe de l'image dans les values Helm."
  value       = azurerm_container_registry.this.login_server
}
