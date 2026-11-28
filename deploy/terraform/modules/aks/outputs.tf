output "id" {
  value = azurerm_kubernetes_cluster.this.id
}

output "name" {
  value = azurerm_kubernetes_cluster.this.name
}

output "oidc_issuer_url" {
  description = "Émetteur des tokens de ServiceAccount, référencé par les identités fédérées."
  value       = azurerm_kubernetes_cluster.this.oidc_issuer_url
}

output "kubelet_object_id" {
  description = "Identité des nodes : c'est elle qui tire les images de l'ACR."
  # one() plutôt que [0] : null au lieu d'une erreur tant que le bloc n'est pas connu (ex. provider simulé en test).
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
  description = "Filtrage FQDN (ACNS sécurité) actif sur le cluster."
  value       = coalesce(one(azurerm_kubernetes_cluster.this.network_profile[0].advanced_networking[*].security_enabled), false)
}
