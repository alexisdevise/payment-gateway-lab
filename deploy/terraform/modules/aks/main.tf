# Cluster AKS : n'héberge QUE l'appli (stateless). Postgres, Key Vault, ACR sont des services managés hors cluster,
# donc le cluster peut être détruit/recréé (ou basculé en blue/green) sans risque pour les données.

terraform {
  required_version = ">= 1.11"

  required_providers {
    azurerm = {
      source  = "hashicorp/azurerm"
      version = "~> 4.45" # network_profile.advanced_networking : azurerm >= 4.45.0
    }
  }
}

# Identité du plan de contrôle, créée AVANT le cluster pour lui donner ses droits réseau à l'avance.
# (Avec une identité SystemAssigned, le rôle ne peut être donné qu'après création : courses au premier apply.)
resource "azurerm_user_assigned_identity" "control_plane" {
  name                = "id-aks-${var.name}"
  resource_group_name = var.resource_group_name
  location            = var.location
  tags                = var.tags
}

# AKS doit pouvoir lire/joindre le sous-réseau (et son NAT Gateway) pour y placer les nodes.
resource "azurerm_role_assignment" "control_plane_network" {
  scope                = var.subnet_id
  role_definition_name = "Network Contributor"
  principal_id         = azurerm_user_assigned_identity.control_plane.principal_id
}

# Dataplane eBPF Cilium : applique les NetworkPolicy, et les CiliumNetworkPolicy (FQDN) si ACNS est activé.
locals {
  network_data_plane = "cilium"
  network_policy     = "cilium"
}

resource "azurerm_kubernetes_cluster" "this" {
  name                = "aks-${var.name}"
  resource_group_name = var.resource_group_name
  location            = var.location
  dns_prefix          = "aks-${var.name}"
  kubernetes_version  = var.kubernetes_version # null = version par défaut d'AKS
  sku_tier            = var.sku_tier           # "Standard" = SLA sur l'API server (prod)

  # Mises à jour automatiques : patchs Kubernetes et image OS des nodes, dans la fenêtre de maintenance d'AKS.
  automatic_upgrade_channel = "patch"
  node_os_upgrade_channel   = "NodeImage"

  # Workload Identity : un pod échange son token de ServiceAccount (émis par l'OIDC issuer du cluster) contre
  # un token Entra ID d'une identité managée. Aucun secret client stocké dans le cluster.
  oidc_issuer_enabled       = true
  workload_identity_enabled = true

  # Accès à l'API Kubernetes : uniquement via Entra ID + Azure RBAC, pas de kubeconfig admin à certificat.
  local_account_disabled            = true
  role_based_access_control_enabled = true
  azure_active_directory_role_based_access_control {
    azure_rbac_enabled = true
    tenant_id          = var.tenant_id
  }

  # Cluster privé : l'API server n'a pas d'IP publique (le pipeline de déploiement doit être dans le VNet).
  private_cluster_enabled = var.private_cluster_enabled
  # "az aks command invoke" contourne le réseau privé de l'API server : coupé quand le cluster est privé.
  run_command_enabled = var.run_command_enabled

  # Cluster public (dev) : l'API server n'accepte que ces IP. Sans objet pour un cluster privé.
  dynamic "api_server_access_profile" {
    for_each = var.private_cluster_enabled ? [] : [1]
    content {
      authorized_ip_ranges = var.api_server_authorized_ip_ranges
    }
  }

  # Pool système : uniquement les pods système (CoreDNS, metrics-server, konnectivity...), via un taint
  # CriticalAddonsOnly. L'appli va sur le pool "apps" : une appli qui s'emballe ne prive pas CoreDNS de CPU.
  default_node_pool {
    name                         = "system"
    vm_size                      = var.system_node_pool.vm_size
    vnet_subnet_id               = var.subnet_id
    zones                        = var.zones
    auto_scaling_enabled         = true
    min_count                    = var.system_node_pool.min_count
    max_count                    = var.system_node_pool.max_count
    only_critical_addons_enabled = true
    max_pods                     = 110         # explicite : la valeur par défaut dépend du plugin réseau
    temporary_name_for_rotation  = "systemtmp" # permet de changer vm_size sans recréer le cluster

    upgrade_settings {
      max_surge = "33%" # nodes ajoutés pendant une montée de version, pour ne pas réduire la capacité
    }
  }

  identity {
    type         = "UserAssigned"
    identity_ids = [azurerm_user_assigned_identity.control_plane.id]
  }

  network_profile {
    # Azure CNI Overlay : les nodes prennent des IP du VNet, les pods un CIDR privé à part.
    # On ne « brûle » pas une IP du VNet par pod (contrairement au CNI classique).
    network_plugin      = "azure"
    network_plugin_mode = "overlay"
    network_data_plane  = local.network_data_plane
    network_policy      = local.network_policy # applique les NetworkPolicy du namespace payment (comme sur kind)
    pod_cidr            = var.pod_cidr
    service_cidr        = var.service_cidr
    dns_service_ip      = var.dns_service_ip

    # Advanced Container Networking Services (ACNS), volet sécurité : filtrage FQDN (CiliumNetworkPolicy toFQDNs,
    # proxy DNS de Cilium sur chaque node). Le chart l'utilise pour n'autoriser le HTTPS sortant que vers les PSP.
    # Option PAYANTE (facturée par node). L'observabilité (Hubble, métriques de flux) n'est pas activée ici.
    dynamic "advanced_networking" {
      for_each = var.advanced_networking_security_enabled ? [1] : []
      content {
        security_enabled      = true
        observability_enabled = false
      }
    }

    # Egress par la NAT Gateway du sous-réseau : IP sortante fixe pour les whitelists des PSP.
    outbound_type = "userAssignedNATGateway"
  }

  # Add-on "application routing" : ingress controller NGINX managé, namespace app-routing-system (référencé par la
  # NetworkPolicy du chart). Sans zone DNS gérée ici : l'entrée publique passera par Application Gateway / WAF.
  web_app_routing {
    dns_zone_ids = []
  }

  # Container Insights : logs des conteneurs (les logs JSON ECS de l'appli) vers Log Analytics.
  oms_agent {
    log_analytics_workspace_id      = var.log_analytics_workspace_id
    msi_auth_for_monitoring_enabled = true
  }

  tags = var.tags

  depends_on = [azurerm_role_assignment.control_plane_network]

  lifecycle {
    # L'autoscaler change le nombre de nodes : sans ça, chaque plan voudrait le remettre à sa valeur initiale.
    ignore_changes = [default_node_pool[0].node_count]

    # Le filtrage FQDN d'ACNS n'existe qu'avec le dataplane Cilium : c'est l'API AKS qui l'impose. Les locals
    # valent "cilium" en dur, donc cette condition ne peut pas échouer aujourd'hui : simple fil d'alarme si un
    # refactor rend le dataplane configurable (vérifié en changeant le local sur une copie).
    precondition {
      condition     = !var.advanced_networking_security_enabled || (local.network_data_plane == "cilium" && local.network_policy == "cilium")
      error_message = "advanced_networking_security_enabled (filtrage FQDN ACNS) exige network_data_plane = network_policy = \"cilium\"."
    }
  }
}

# --- Container Insights en identité managée -----------------------------------------------------------------
# Avec msi_auth_for_monitoring_enabled, l'agent ne lit plus sa configuration dans le workspace mais dans une Data
# Collection Rule (DCR) associée au cluster. Sans DCR, rien n'est collecté.
# Variables d'environnement : la DCR ne sait pas les exclure ; c'est la ConfigMap container-azm-ms-agentconfig
# (deploy/k8s/addons/azure-monitor-agentconfig.yml, env_var désactivé) et AZMON_COLLECT_ENV=false du chart.
locals {
  container_insights_streams = [
    "Microsoft-ContainerLogV2", # logs stdout/stderr (JSON ECS de l'appli), schéma v2
    "Microsoft-KubeEvents",
    "Microsoft-KubePodInventory",
    "Microsoft-KubeNodeInventory",
    "Microsoft-KubePVInventory",
    "Microsoft-KubeServices",
    "Microsoft-KubeMonAgentEvents",
    "Microsoft-InsightsMetrics",
    "Microsoft-ContainerInventory",
    "Microsoft-ContainerNodeInventory",
    "Microsoft-Perf",
  ]
}

resource "azurerm_monitor_data_collection_rule" "container_insights" {
  name                = "dcr-ci-${var.name}"
  resource_group_name = var.resource_group_name
  location            = var.location
  tags                = var.tags

  destinations {
    log_analytics {
      name                  = "ciworkspace"
      workspace_resource_id = var.log_analytics_workspace_id
    }
  }

  data_flow {
    streams      = local.container_insights_streams
    destinations = ["ciworkspace"]
  }

  data_sources {
    extension {
      name           = "ContainerInsightsExtension"
      extension_name = "ContainerInsights"
      streams        = local.container_insights_streams
      extension_json = jsonencode({
        dataCollectionSettings = {
          interval               = "1m"
          namespaceFilteringMode = "Off"
          enableContainerLogV2   = true
        }
      })
    }
  }
}

resource "azurerm_monitor_data_collection_rule_association" "container_insights" {
  name                    = "ContainerInsightsExtension"
  target_resource_id      = azurerm_kubernetes_cluster.this.id
  data_collection_rule_id = azurerm_monitor_data_collection_rule.container_insights.id
}

# Audit de l'API Kubernetes (écritures : "kube-audit-admin") et des authentifications Entra ("guard").
resource "azurerm_monitor_diagnostic_setting" "this" {
  name                       = "diag-aks-${var.name}"
  target_resource_id         = azurerm_kubernetes_cluster.this.id
  log_analytics_workspace_id = var.log_analytics_workspace_id

  enabled_log {
    category = "kube-audit-admin"
  }

  enabled_log {
    category = "guard"
  }
}

resource "azurerm_kubernetes_cluster_node_pool" "apps" {
  name                  = "apps"
  kubernetes_cluster_id = azurerm_kubernetes_cluster.this.id
  mode                  = "User"
  vm_size               = var.apps_node_pool.vm_size
  vnet_subnet_id        = var.subnet_id
  zones                 = var.zones
  auto_scaling_enabled  = true
  max_pods              = 110
  min_count             = var.apps_node_pool.min_count
  max_count             = var.apps_node_pool.max_count

  node_labels = {
    "workload" = "payment"
  }

  upgrade_settings {
    max_surge = "33%"
  }

  tags = var.tags

  lifecycle {
    ignore_changes = [node_count]
  }
}
