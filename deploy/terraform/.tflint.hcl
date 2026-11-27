# Configuration tflint (lancé par la CI : tflint --init puis tflint --recursive).
plugin "terraform" {
  enabled = true
  preset  = "recommended"
}

# Règles propres à Azure : SKU de VM inexistants, noms invalides, etc.
plugin "azurerm" {
  enabled = true
  version = "0.28.0"
  source  = "github.com/terraform-linters/tflint-ruleset-azurerm"
}
