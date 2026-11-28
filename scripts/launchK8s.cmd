@echo off
rem Deploys the lab to the Docker Desktop Kubernetes cluster (kind mode). POSIX equivalent: scripts/k8s-up.sh.
setlocal
cd /d "%~dp0.." || exit /b 1

if not exist .env (
    echo [ERROR] .env not found. Create it from the template:  copy .env.example .env
    exit /b 1
)

rem Every lab object lives in this namespace (see deploy/k8s/k8s-local.yml).
set NS=payment

echo [1/7] Switching to the docker-desktop context...
kubectl config use-context docker-desktop
if %errorlevel% neq 0 goto :error

echo [2/7] Building the local image...
docker build -t payment-gateway-lab:local .
if %errorlevel% neq 0 goto :error

echo [3/7] Importing the image into every cluster node...
docker save payment-gateway-lab:local -o payment-gateway-lab.tar
if %errorlevel% neq 0 goto :error

rem Nodes are read from the cluster (1, 3 or 5): in kind mode, the node name is the Docker container name.
rem The ^= is required: inside for /f, cmd treats an unescaped "=" as a separator.
for /f "delims=" %%n in ('kubectl get nodes --no-headers -o custom-columns^=:metadata.name') do (
    echo   -^> %%n
    docker exec -i %%n ctr -n k8s.io images import - < payment-gateway-lab.tar
    if errorlevel 1 (
        del /f /q payment-gateway-lab.tar 2>nul
        goto :error
    )
)
del /f /q payment-gateway-lab.tar

echo [4/7] metrics-server (needed by the HorizontalPodAutoscaler)...
rem Docker Desktop does not ship it and loses it when it recreates the cluster, so it is applied on every run.
kubectl apply -f deploy/k8s/addons/metrics-server.yml
if %errorlevel% neq 0 goto :error

echo [5/7] Namespace %NS% and Secret from .env...
rem create --dry-run=client -o yaml ^| apply: create or update, so the script can be re-run.
rem The namespace must exist before the Secret, and the Secret before the pods that read it.
kubectl create namespace %NS% --dry-run=client -o yaml | kubectl apply -f -
if %errorlevel% neq 0 goto :error
kubectl create secret generic payment-secrets -n %NS% --from-env-file=.env --dry-run=client -o yaml | kubectl apply -f -
if %errorlevel% neq 0 goto :error

echo [6/7] Applying the manifests...
kubectl apply -f deploy/k8s/k8s-local.yml
if %errorlevel% neq 0 goto :error
rem Restart the app to pick up the new image and the Secret (env vars are only read at pod start).
rem Postgres is not restarted: its data lives on the PVC postgres-data-postgres-0.
rem POSTGRES_USER / POSTGRES_PASSWORD are only read when an EMPTY volume is initialised. After changing them in .env,
rem start from a new volume (deletes all data):
rem   kubectl delete statefulset/postgres pvc/postgres-data-postgres-0 -n payment   then re-run this script.
kubectl rollout restart deployment/payment-app -n %NS%
if %errorlevel% neq 0 goto :error

echo [7/7] Waiting for the rollouts...
rem 180 s: the Postgres startupProbe allows 150 s (first initialisation of an empty volume).
kubectl rollout status statefulset/postgres -n %NS% --timeout=180s
if %errorlevel% neq 0 goto :error
rem 300 s: 3 pods replaced one at a time, each with up to 150 s of startupProbe.
kubectl rollout status deployment/payment-app -n %NS% --timeout=300s
if %errorlevel% neq 0 goto :error

echo.
rem LoadBalancer Service: Docker Desktop publishes the port on the host, no port-forward needed.
echo Application deployed on http://localhost:8080
kubectl get pods,svc,hpa,pdb -n %NS% -o wide
exit /b 0

:error
set RC=%errorlevel%
if "%RC%"=="0" set RC=1
echo.
echo [ERROR] The previous step failed (exit code %RC%).
exit /b %RC%
