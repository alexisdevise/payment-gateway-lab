output "vnet_id" {
  value = azurerm_virtual_network.this.id
}

output "subnet_ids" {
  description = "Subnet ids, by key."
  value       = { for k, s in azurerm_subnet.this : k => s.id }
  # A consumer (AKS with outboundType NAT) must only see the id once the NAT Gateway is associated; otherwise AKS
  # could be created first, and its creation fails.
  depends_on = [azurerm_subnet_nat_gateway_association.this, azurerm_subnet_network_security_group_association.this]
}

output "subnet_address_prefixes" {
  description = "Address plan, by key (known at plan time: useful for tests and docs)."
  value       = { for k, s in azurerm_subnet.this : k => s.address_prefixes }
}

output "private_dns_zone_ids" {
  description = "Private DNS zone ids, by key."
  value       = { for k, z in azurerm_private_dns_zone.this : k => z.id }
  # Postgres fails if the zone is not linked to the VNet yet: the id is only published after the link.
  depends_on = [azurerm_private_dns_zone_virtual_network_link.this]
}

output "nat_public_ip" {
  description = "Fixed outbound IP, to give to the PSPs for their allowlist."
  value       = azurerm_public_ip.nat.ip_address
}
