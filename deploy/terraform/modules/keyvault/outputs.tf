output "id" {
  value = azurerm_key_vault.this.id
  # Qui écrit un secret avec cet id attend que les rôles soient effectifs (voir time_sleep.rbac_propagation).
  depends_on = [time_sleep.rbac_propagation]
}

output "vault_uri" {
  description = "Ex. https://kv-payment-dev-frc.vault.azure.net/ : à donner au SecretStore d'External Secrets."
  value       = azurerm_key_vault.this.vault_uri
}

output "public_network_access_enabled" {
  value = azurerm_key_vault.this.public_network_access_enabled
}

output "network_default_action" {
  value = azurerm_key_vault.this.network_acls[0].default_action
}

output "role_assignment_keys" {
  description = "Clés des rôles donnés sur le coffre (ex. deployer, eso) : vérifiables au plan, contrairement aux principal_id."
  value       = sort(keys(var.role_assignments))
}
