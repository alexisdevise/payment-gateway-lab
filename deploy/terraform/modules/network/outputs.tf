output "vnet_id" {
  value = azurerm_virtual_network.this.id
}

output "subnet_ids" {
  description = "Id des sous-réseaux, par clé."
  value       = { for k, s in azurerm_subnet.this : k => s.id }
  # Un consommateur (AKS en outboundType NAT) ne doit voir l'id qu'une fois la NAT Gateway associée :
  # sinon AKS pourrait être créé avant, et sa création échoue.
  depends_on = [azurerm_subnet_nat_gateway_association.this]
}

output "private_dns_zone_ids" {
  description = "Id des zones DNS privées, par clé."
  value       = { for k, z in azurerm_private_dns_zone.this : k => z.id }
  # Postgres échoue si la zone n'est pas encore liée au VNet : on ne publie l'id qu'après le lien.
  depends_on = [azurerm_private_dns_zone_virtual_network_link.this]
}

output "nat_public_ip" {
  description = "IP sortante fixe, à communiquer aux PSP pour leur whitelist."
  value       = azurerm_public_ip.nat.ip_address
}
