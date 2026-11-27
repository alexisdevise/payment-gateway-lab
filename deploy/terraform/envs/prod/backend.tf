# State distant dans le compte de stockage créé par ../../bootstrap.
# Un conteneur par environnement (tfstate-prod), RBAC par conteneur : voir ../../bootstrap.
# Configuration partielle : les valeurs sont dans backend.hcl (voir backend.hcl.example), passées à l'init :
#   terraform init -backend-config=backend.hcl
# Un backend ne peut pas lire de variables : c'est la façon standard de garder le code identique entre envs.
terraform {
  backend "azurerm" {
    key              = "payment/prod.tfstate" # un state par environnement : un apply en prod ne touche jamais la dev
    use_azuread_auth = true                   # accès au blob via Entra ID (les clés du compte sont désactivées)
  }
}
