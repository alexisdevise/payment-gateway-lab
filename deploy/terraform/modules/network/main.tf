# Réseau du spoke "payment" : VNet, sous-réseaux, NAT Gateway (egress à IP fixe), zones DNS privées.
# En landing zone CAF, ce VNet serait appairé (peering) au hub de l'équipe plateforme (firewall, DNS, VPN).

terraform {
  required_providers {
    azurerm = {
      source  = "hashicorp/azurerm"
      version = "~> 4.40"
    }
  }
}

resource "azurerm_virtual_network" "this" {
  name                = "vnet-${var.name}"
  resource_group_name = var.resource_group_name
  location            = var.location
  address_space       = var.address_space
  tags                = var.tags
}

# for_each sur une map (et pas count sur une liste) : chaque sous-réseau a une clé stable ("aks", "postgres"...).
# Avec count, retirer un élément au milieu de la liste décalerait les index et recréerait les suivants.
resource "azurerm_subnet" "this" {
  for_each = var.subnets

  name                 = "snet-${each.key}"
  resource_group_name  = var.resource_group_name
  virtual_network_name = azurerm_virtual_network.this.name
  address_prefixes     = each.value.address_prefixes

  private_endpoint_network_policies = each.value.private_endpoint_network_policies

  # Bloc présent seulement si le sous-réseau est délégué (ex. PostgreSQL Flexible Server).
  dynamic "delegation" {
    for_each = each.value.delegation == null ? [] : [each.value.delegation]
    content {
      name = delegation.value.name
      service_delegation {
        name    = delegation.value.service
        actions = delegation.value.actions
      }
    }
  }
}

# --- Egress : NAT Gateway ---------------------------------------------------------------------------------------
# Toutes les sorties d'AKS (appels aux PSP) partent de CETTE IP publique fixe : les PSP peuvent la whitelister.
# Sans NAT Gateway, l'IP sortante d'un load balancer AKS peut changer et les ports SNAT s'épuisent sous charge.

resource "azurerm_public_ip" "nat" {
  name                = "pip-nat-${var.name}"
  resource_group_name = var.resource_group_name
  location            = var.location
  allocation_method   = "Static"
  sku                 = "Standard"
  zones               = var.nat_zones
  tags                = var.tags
}

resource "azurerm_nat_gateway" "this" {
  name                    = "ng-${var.name}"
  resource_group_name     = var.resource_group_name
  location                = var.location
  sku_name                = "Standard"
  idle_timeout_in_minutes = 4
  zones                   = length(var.nat_zones) > 0 ? [var.nat_zones[0]] : null # une NAT Gateway est zonale
  tags                    = var.tags
}

resource "azurerm_nat_gateway_public_ip_association" "this" {
  nat_gateway_id       = azurerm_nat_gateway.this.id
  public_ip_address_id = azurerm_public_ip.nat.id
}

resource "azurerm_subnet_nat_gateway_association" "this" {
  for_each = toset(var.nat_subnet_keys)

  subnet_id      = azurerm_subnet.this[each.key].id
  nat_gateway_id = azurerm_nat_gateway.this.id
}

# --- DNS privé --------------------------------------------------------------------------------------------------
# Les Private Endpoints (Key Vault, ACR) et Postgres en VNet ont une IP privée : ces zones font résoudre leur
# FQDN public vers cette IP depuis le VNet. En landing zone, les zones vivent dans le hub (partagées).

resource "azurerm_private_dns_zone" "this" {
  for_each = var.private_dns_zones

  name                = each.value
  resource_group_name = var.resource_group_name
  tags                = var.tags
}

resource "azurerm_private_dns_zone_virtual_network_link" "this" {
  for_each = var.private_dns_zones

  name                  = "link-${each.key}-${var.name}"
  resource_group_name   = var.resource_group_name
  private_dns_zone_name = azurerm_private_dns_zone.this[each.key].name
  virtual_network_id    = azurerm_virtual_network.this.id
  registration_enabled  = false
  tags                  = var.tags
}
