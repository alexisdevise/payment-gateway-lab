output "id" {
  value = azurerm_kubernetes_cluster.this.id
}

output "name" {
  value = azurerm_kubernetes_cluster.this.name
}

output "oidc_issuer_url" {
  description = "Issuer of the ServiceAccount tokens, referenced by the federated identities."
  value       = azurerm_kubernetes_cluster.this.oidc_issuer_url
}

output "kubelet_object_id" {
  description = "Node identity: the one that pulls images from the ACR."
  # one() rather than [0]: null instead of an error while the block is unknown (e.g. mocked provider in tests).
  value = one(azurerm_kubernetes_cluster.this.kubelet_identity[*].object_id)
}

output "sku_tier" {
  value = azurerm_kubernetes_cluster.this.sku_tier
}

output "private_cluster_enabled" {
  value = azurerm_kubernetes_cluster.this.private_cluster_enabled
}

output "run_command_enabled" {
  value = azurerm_kubernetes_cluster.this.run_command_enabled
}

output "advanced_networking_security_enabled" {
  description = "FQDN filtering (ACNS security) enabled on the cluster."
  value       = coalesce(one(azurerm_kubernetes_cluster.this.network_profile[0].advanced_networking[*].security_enabled), false)
}
