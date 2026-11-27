output "id" {
  value = azurerm_postgresql_flexible_server.this.id
}

output "fqdn" {
  value = azurerm_postgresql_flexible_server.this.fqdn
}

output "jdbc_url" {
  description = "Valeur de DB_URL pour l'appli (TLS obligatoire côté serveur)."
  value       = "jdbc:postgresql://${azurerm_postgresql_flexible_server.this.fqdn}:5432/${azurerm_postgresql_flexible_server_database.this.name}?sslmode=require"
}

output "high_availability_enabled" {
  value = length(azurerm_postgresql_flexible_server.this.high_availability) > 0
}

output "geo_redundant_backup_enabled" {
  value = azurerm_postgresql_flexible_server.this.geo_redundant_backup_enabled
}
