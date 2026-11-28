output "id" {
  value = azurerm_key_vault.this.id
  # Anyone writing a secret with this id waits for the roles to be effective (see time_sleep.rbac_propagation).
  depends_on = [time_sleep.rbac_propagation]
}

output "vault_uri" {
  description = "E.g. https://kv-payment-dev-frc.vault.azure.net/: to give to the External Secrets SecretStore."
  value       = azurerm_key_vault.this.vault_uri
}

output "public_network_access_enabled" {
  value = azurerm_key_vault.this.public_network_access_enabled
}

output "network_default_action" {
  value = azurerm_key_vault.this.network_acls[0].default_action
}

output "role_assignment_keys" {
  description = "Keys of the roles granted on the vault (e.g. deployer, eso): checkable at plan time, unlike the principal_id values."
  value       = sort(keys(var.role_assignments))
}
