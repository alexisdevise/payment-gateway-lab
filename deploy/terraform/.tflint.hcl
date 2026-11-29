# tflint configuration (run by CI: tflint --init then tflint --recursive).
plugin "terraform" {
  enabled = true
  preset  = "recommended"
}

# Azure-specific rules: non-existent VM SKUs, invalid names, etc.
plugin "azurerm" {
  enabled = true
  version = "0.28.0"
  source  = "github.com/terraform-linters/tflint-ruleset-azurerm"
}
