# Le contrat entre Terraform (le socle) et Helm (l'appli) : ces valeurs alimentent les values du chart.
# Aucun secret ici : les secrets passent par Key Vault + External Secrets, jamais par un output.

output "aks_name" {
  value = module.aks.name
}

output "resource_group_name" {
  value = azurerm_resource_group.this.name
}

output "acr_login_server" {
  value = module.acr.login_server
}

output "key_vault_uri" {
  value = module.keyvault.vault_uri
}

output "db_url" {
  value = module.postgres.jdbc_url
}

output "workload_identity_client_id" {
  description = "Annotation azure.workload.identity/client-id du ServiceAccount payment/payment-app."
  value       = azurerm_user_assigned_identity.payment_app.client_id
}

output "egress_public_ip" {
  description = "IP sortante fixe à donner aux PSP."
  value       = module.network.nat_public_ip
}
