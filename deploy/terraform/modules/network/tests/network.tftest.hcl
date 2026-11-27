# Tests du module réseau, hors ligne (provider simulé).

mock_provider "azurerm" {}

variables {
  name                = "payment-test-frc"
  resource_group_name = "rg-test"
  location            = "francecentral"
  address_space       = ["10.20.0.0/16"]
  subnets = {
    aks = {
      address_prefixes = ["10.20.0.0/22"]
    }
    postgres = {
      address_prefixes = ["10.20.4.0/24"]
      nsg_rules = [
        { name = "allow-aks-postgres", priority = 100, access = "Allow", protocol = "Tcp", source_address_prefixes = ["10.20.0.0/22"], destination_port_ranges = ["5432"] },
        { name = "deny-all-inbound", priority = 4096, access = "Deny", protocol = "*", source_address_prefixes = ["*"], destination_port_ranges = ["*"] },
      ]
      delegation = {
        name    = "postgres-flexible"
        service = "Microsoft.DBforPostgreSQL/flexibleServers"
        actions = ["Microsoft.Network/virtualNetworks/subnets/join/action"]
      }
    }
  }
  nat_subnet_keys = ["aks"]
}

run "delegation_et_nat" {
  command = plan

  assert {
    condition     = length(azurerm_subnet.this["postgres"].delegation) == 1 && length(azurerm_subnet.this["aks"].delegation) == 0
    error_message = "Seul snet-postgres doit être délégué."
  }

  assert {
    condition     = keys(azurerm_subnet_nat_gateway_association.this) == ["aks"]
    error_message = "Seul snet-aks doit sortir par la NAT Gateway."
  }

  assert {
    condition     = azurerm_public_ip.nat.allocation_method == "Static" && azurerm_public_ip.nat.sku == "Standard"
    error_message = "L'IP d'egress doit être statique (whitelist PSP)."
  }
}

run "refuse_une_cle_nat_inconnue" {
  command = plan

  variables {
    nat_subnet_keys = ["aks", "inconnu"]
  }

  expect_failures = [var.nat_subnet_keys]
}

run "nsg_seulement_sur_les_sous_reseaux_qui_le_demandent" {
  command = plan

  assert {
    condition     = keys(azurerm_network_security_group.this) == ["postgres"]
    error_message = "Un NSG n'est attendu que sur snet-postgres (seul à déclarer des nsg_rules)."
  }

  assert {
    condition = anytrue([
      for r in azurerm_network_security_group.this["postgres"].security_rule :
      r.name == "allow-aks-postgres" && r.source_address_prefix == "10.20.0.0/22" && r.destination_port_range == "5432"
    ])
    error_message = "La règle 5432 depuis snet-aks est attendue."
  }

  assert {
    condition = anytrue([
      for r in azurerm_network_security_group.this["postgres"].security_rule :
      r.access == "Deny" && r.source_address_prefix == "*" && r.priority == 4096
    ])
    error_message = "Un refus explicite (priorité 4096) doit terminer les règles."
  }
}

run "refuse_une_priorite_nsg_hors_bornes" {
  command = plan

  variables {
    subnets = {
      aks = {
        address_prefixes = ["10.20.0.0/22"]
        nsg_rules = [
          { name = "bad", priority = 65000, access = "Deny", protocol = "*", source_address_prefixes = ["*"], destination_port_ranges = ["*"] },
        ]
      }
    }
  }

  expect_failures = [var.subnets]
}
