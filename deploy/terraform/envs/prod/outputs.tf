# Contrat Terraform -> Helm : voir deploy/helm/payment-app/values-azure-prod.yaml. Aucun secret ici.

output "resource_group_name" {
  value = module.payment.resource_group_name
}

output "aks_name" {
  value = module.payment.aks_name
}

output "acr_login_server" {
  value = module.payment.acr_login_server
}

output "key_vault_uri" {
  value = module.payment.key_vault_uri
}

output "db_url" {
  value = module.payment.db_url
}

output "app_identity_client_id" {
  value = module.payment.app_identity_client_id
}

output "app_identity_name" {
  value = module.payment.app_identity_name
}

output "app_identity_principal_id" {
  value = module.payment.app_identity_principal_id
}

output "eso_identity_client_id" {
  value = module.payment.eso_identity_client_id
}

output "egress_public_ip" {
  value = module.payment.egress_public_ip
}

output "tenant_id" {
  value = module.payment.tenant_id
}

output "posture" {
  value = module.payment.posture
}

output "key_vault_admin_uri" {
  value = module.payment.key_vault_admin_uri
}
