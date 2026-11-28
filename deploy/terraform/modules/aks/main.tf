# AKS cluster: hosts ONLY the (stateless) app. Postgres, Key Vault and ACR are managed services outside the cluster,
# so the cluster can be destroyed / recreated (or switched blue/green) without risk to the data.

terraform {
  required_version = ">= 1.11"

  required_providers {
    azurerm = {
      source  = "hashicorp/azurerm"
      version = "~> 4.45" # network_profile.advanced_networking: azurerm >= 4.45.0
    }
  }
}

# Control-plane identity, created BEFORE the cluster so its network rights are granted in advance (with a
# SystemAssigned identity the role can only be granted after creation: races on the first apply).
resource "azurerm_user_assigned_identity" "control_plane" {
  name                = "id-aks-${var.name}"
  resource_group_name = var.resource_group_name
  location            = var.location
  tags                = var.tags
}

# AKS must read / join the subnet (and its NAT Gateway) to place the nodes in it.
resource "azurerm_role_assignment" "control_plane_network" {
  scope                = var.subnet_id
  role_definition_name = "Network Contributor"
  principal_id         = azurerm_user_assigned_identity.control_plane.principal_id
}

# Cilium eBPF dataplane: enforces NetworkPolicies, and CiliumNetworkPolicies (FQDN) when ACNS is on.
locals {
  network_data_plane = "cilium"
  network_policy     = "cilium"
}

resource "azurerm_kubernetes_cluster" "this" {
  name                = "aks-${var.name}"
  resource_group_name = var.resource_group_name
  location            = var.location
  dns_prefix          = "aks-${var.name}"
  kubernetes_version  = var.kubernetes_version # null = AKS default version
  sku_tier            = var.sku_tier           # "Standard" = API server SLA (prod)

  # Automatic upgrades: Kubernetes patches and node OS image, within the AKS maintenance window.
  automatic_upgrade_channel = "patch"
  node_os_upgrade_channel   = "NodeImage"

  # Workload Identity: a pod exchanges its ServiceAccount token (issued by the cluster OIDC issuer) for an Entra ID
  # token of a managed identity. No client secret stored in the cluster.
  oidc_issuer_enabled       = true
  workload_identity_enabled = true

  # Kubernetes API access only through Entra ID + Azure RBAC, no certificate-based admin kubeconfig.
  local_account_disabled            = true
  role_based_access_control_enabled = true
  azure_active_directory_role_based_access_control {
    azure_rbac_enabled = true
    tenant_id          = var.tenant_id
  }

  # Private cluster: the API server has no public IP (the deployment pipeline must run inside the VNet).
  private_cluster_enabled = var.private_cluster_enabled
  # "az aks command invoke" bypasses the API server's private network: off when the cluster is private.
  run_command_enabled = var.run_command_enabled

  # Public cluster (dev): the API server only accepts these IPs. Not applicable to a private cluster.
  dynamic "api_server_access_profile" {
    for_each = var.private_cluster_enabled ? [] : [1]
    content {
      authorized_ip_ranges = var.api_server_authorized_ip_ranges
    }
  }

  # System pool: system pods only (CoreDNS, metrics-server, konnectivity...), through a CriticalAddonsOnly taint.
  # The app goes to the "apps" pool, so a runaway app cannot starve CoreDNS of CPU.
  default_node_pool {
    name                         = "system"
    vm_size                      = var.system_node_pool.vm_size
    vnet_subnet_id               = var.subnet_id
    zones                        = var.zones
    auto_scaling_enabled         = true
    min_count                    = var.system_node_pool.min_count
    max_count                    = var.system_node_pool.max_count
    only_critical_addons_enabled = true
    max_pods                     = 110         # explicit: the default depends on the network plugin
    temporary_name_for_rotation  = "systemtmp" # allows changing vm_size without recreating the cluster

    upgrade_settings {
      max_surge = "33%" # extra nodes during an upgrade, so capacity does not drop
    }
  }

  identity {
    type         = "UserAssigned"
    identity_ids = [azurerm_user_assigned_identity.control_plane.id]
  }

  network_profile {
    # Azure CNI Overlay: nodes take VNet IPs, pods a separate private CIDR, so the VNet does not spend one IP per
    # pod (unlike classic CNI).
    network_plugin      = "azure"
    network_plugin_mode = "overlay"
    network_data_plane  = local.network_data_plane
    network_policy      = local.network_policy # enforces the payment namespace NetworkPolicies (as on kind)
    pod_cidr            = var.pod_cidr
    service_cidr        = var.service_cidr
    dns_service_ip      = var.dns_service_ip

    # Advanced Container Networking Services (ACNS), security part: FQDN filtering (CiliumNetworkPolicy toFQDNs,
    # Cilium DNS proxy on every node). The chart uses it to allow outbound HTTPS to the PSPs only.
    # PAID option (billed per node). Observability (Hubble, flow metrics) is not enabled here.
    dynamic "advanced_networking" {
      for_each = var.advanced_networking_security_enabled ? [1] : []
      content {
        security_enabled      = true
        observability_enabled = false
      }
    }

    # Egress through the subnet NAT Gateway: fixed outbound IP for the PSP allowlists.
    outbound_type = "userAssignedNATGateway"
  }

  # "application routing" add-on: managed NGINX ingress controller, namespace app-routing-system (referenced by the
  # chart NetworkPolicy). No DNS zone managed here: public ingress will go through Application Gateway / WAF.
  web_app_routing {
    dns_zone_ids = []
  }

  # Container Insights: container logs (the app's ECS JSON logs) to Log Analytics.
  oms_agent {
    log_analytics_workspace_id      = var.log_analytics_workspace_id
    msi_auth_for_monitoring_enabled = true
  }

  tags = var.tags

  depends_on = [azurerm_role_assignment.control_plane_network]

  lifecycle {
    # The autoscaler changes the node count: without this, every plan would reset it to its initial value.
    ignore_changes = [default_node_pool[0].node_count]

    # ACNS FQDN filtering only exists with the Cilium dataplane (enforced by the AKS API). The locals hard-code
    # "cilium", so this condition cannot fail today: it is a tripwire in case a refactor makes the dataplane
    # configurable (checked by changing the local on a copy).
    precondition {
      condition     = !var.advanced_networking_security_enabled || (local.network_data_plane == "cilium" && local.network_policy == "cilium")
      error_message = "advanced_networking_security_enabled (ACNS FQDN filtering) requires network_data_plane = network_policy = \"cilium\"."
    }
  }
}

# --- Container Insights with managed identity ---------------------------------------------------------------------
# With msi_auth_for_monitoring_enabled, the agent reads its configuration from a Data Collection Rule (DCR)
# associated with the cluster, not from the workspace. Without a DCR nothing is collected.
# Environment variables: the DCR cannot exclude them; the container-azm-ms-agentconfig ConfigMap
# (deploy/k8s/addons/azure-monitor-agentconfig.yml, env_var off) and the chart's AZMON_COLLECT_ENV=false do.
locals {
  container_insights_streams = [
    "Microsoft-ContainerLogV2", # stdout/stderr logs (the app's ECS JSON), v2 schema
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

# Kubernetes API audit (writes: "kube-audit-admin") and Entra authentications ("guard").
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
