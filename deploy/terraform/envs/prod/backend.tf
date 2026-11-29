# Remote state in the storage account created by ../../bootstrap.
# One container per environment (tfstate-prod), RBAC per container: see ../../bootstrap.
# Partial configuration: the values are in backend.hcl (see backend.hcl.example), passed at init:
#   terraform init -backend-config=backend.hcl
# A backend cannot read variables: this is the standard way to keep the code identical across envs.
terraform {
  backend "azurerm" {
    key              = "payment/prod.tfstate" # one state per environment: an apply in prod never touches dev
    use_azuread_auth = true                   # blob access through Entra ID (account keys are disabled)
  }
}
