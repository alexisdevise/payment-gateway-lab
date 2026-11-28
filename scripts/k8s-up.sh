#!/usr/bin/env bash
# Deploys the lab to the Docker Desktop Kubernetes cluster (kind mode). Windows equivalent: scripts/launchK8s.cmd.
set -euo pipefail
cd "$(dirname "$0")/.."

NS=payment                      # every lab object lives in this namespace (see deploy/k8s/k8s-local.yml)
IMAGE=payment-gateway-lab:local
CONTEXT=${KUBE_CONTEXT:-docker-desktop}

if [[ ! -f .env ]]; then
  echo "[ERROR] .env not found. Create it from the template:  cp .env.example .env" >&2
  exit 1
fi

echo "[1/7] Switching to the $CONTEXT context..."
kubectl config use-context "$CONTEXT"

echo "[2/7] Building the local image..."
docker build -t "$IMAGE" .

echo "[3/7] Importing the image into every cluster node..."
tar_file=$(mktemp)
trap 'rm -f "$tar_file"' EXIT
docker save "$IMAGE" -o "$tar_file"
# In kind mode, the node name is the Docker container name.
for node in $(kubectl get nodes --no-headers -o custom-columns=:metadata.name); do
  echo "  -> $node"
  docker exec -i "$node" ctr -n k8s.io images import - < "$tar_file"
done

echo "[4/7] metrics-server (needed by the HorizontalPodAutoscaler)..."
# Docker Desktop does not ship it and loses it when it recreates the cluster, so it is applied on every run.
kubectl apply -f deploy/k8s/addons/metrics-server.yml

echo "[5/7] Namespace $NS and Secret from .env..."
# create --dry-run=client -o yaml | apply: create or update, so the script can be re-run.
kubectl create namespace "$NS" --dry-run=client -o yaml | kubectl apply -f -
kubectl create secret generic payment-secrets -n "$NS" --from-env-file=.env --dry-run=client -o yaml | kubectl apply -f -

echo "[6/7] Applying the manifests..."
kubectl apply -f deploy/k8s/k8s-local.yml
# Restart the app to pick up the new image and the Secret (env vars are only read at pod start).
# Postgres keeps running: POSTGRES_USER / POSTGRES_PASSWORD are only read when an EMPTY volume is initialised, so
# after changing them in .env, delete statefulset/postgres and pvc/postgres-data-postgres-0 (all data) and re-run.
kubectl rollout restart deployment/payment-app -n "$NS"

echo "[7/7] Waiting for the rollouts..."
# 180 s: the Postgres startupProbe allows 150 s. 300 s: 3 app pods replaced one at a time, up to 150 s each.
kubectl rollout status statefulset/postgres -n "$NS" --timeout=180s
kubectl rollout status deployment/payment-app -n "$NS" --timeout=300s

echo
echo "Application deployed on http://localhost:8080"   # LoadBalancer Service: published on the host by Docker Desktop
kubectl get pods,svc,hpa,pdb -n "$NS" -o wide
