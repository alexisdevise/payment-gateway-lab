# Network of the "payment" spoke: VNet, subnets, NAT Gateway (fixed egress IP), private DNS zones.
# In a CAF landing zone, this VNet would be peered with the platform team's hub (firewall, DNS, VPN).

terraform {
  required_version = ">= 1.11"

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

# for_each over a map (not count over a list): each subnet has a stable key ("aks", "postgres"...). With count,
# removing an item in the middle would shift the indexes and recreate the following subnets.
resource "azurerm_subnet" "this" {
  for_each = var.subnets

  name                 = "snet-${each.key}"
  resource_group_name  = var.resource_group_name
  virtual_network_name = azurerm_virtual_network.this.name
  address_prefixes     = each.value.address_prefixes

  private_endpoint_network_policies = each.value.private_endpoint_network_policies

  # Only present when the subnet is delegated (e.g. PostgreSQL Flexible Server).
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

# --- NSG: L4 filtering per subnet -------------------------------------------------------------------------------
# An NSG is only created for subnets that declare nsg_rules. The Azure default rules (AllowVnetInBound, priority
# 65000) let the whole VNet in, so each list ends with an explicit deny with a higher priority (lower number) than
# 65000.

locals {
  subnets_with_nsg = { for k, s in var.subnets : k => s if s.nsg_rules != null }
}

resource "azurerm_network_security_group" "this" {
  for_each = local.subnets_with_nsg

  name                = "nsg-${each.key}-${var.name}"
  resource_group_name = var.resource_group_name
  location            = var.location
  tags                = var.tags

  dynamic "security_rule" {
    for_each = each.value.nsg_rules
    content {
      name                       = security_rule.value.name
      priority                   = security_rule.value.priority
      direction                  = security_rule.value.direction
      access                     = security_rule.value.access
      protocol                   = security_rule.value.protocol
      source_port_range          = "*"
      destination_address_prefix = security_rule.value.destination_address_prefix
      # Azure distinguishes "one value" (singular attribute, accepts "*" or a service tag) from "a list".
      source_address_prefix   = length(security_rule.value.source_address_prefixes) == 1 ? security_rule.value.source_address_prefixes[0] : null
      source_address_prefixes = length(security_rule.value.source_address_prefixes) > 1 ? security_rule.value.source_address_prefixes : null
      destination_port_range  = length(security_rule.value.destination_port_ranges) == 1 ? security_rule.value.destination_port_ranges[0] : null
      destination_port_ranges = length(security_rule.value.destination_port_ranges) > 1 ? security_rule.value.destination_port_ranges : null
    }
  }
}

resource "azurerm_subnet_network_security_group_association" "this" {
  for_each = local.subnets_with_nsg

  subnet_id                 = azurerm_subnet.this[each.key].id
  network_security_group_id = azurerm_network_security_group.this[each.key].id
}

# --- Egress: NAT Gateway ----------------------------------------------------------------------------------------
# All AKS egress (PSP calls) leaves from THIS fixed public IP, which PSPs can allowlist. Without a NAT Gateway, the
# outbound IP of an AKS load balancer can change and SNAT ports run out under load.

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
  zones                   = length(var.nat_zones) > 0 ? [var.nat_zones[0]] : null # a NAT Gateway is zonal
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

# --- Private DNS ------------------------------------------------------------------------------------------------
# The Private Endpoints (Key Vault, ACR) and VNet-integrated Postgres have private IPs: these zones make their
# public FQDN resolve to that IP from the VNet. In a landing zone, the zones live in the hub (shared).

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
