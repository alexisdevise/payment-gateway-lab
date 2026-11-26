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
  value       = azurerm_kubernetes_cluster.this.kubelet_identity[0].object_id
}
