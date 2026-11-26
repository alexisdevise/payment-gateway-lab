output "id" {
  value = azurerm_key_vault.this.id
}

output "vault_uri" {
  description = "Ex. https://kv-payment-dev-frc.vault.azure.net/ : à donner au SecretStore d'External Secrets."
  value       = azurerm_key_vault.this.vault_uri
}
