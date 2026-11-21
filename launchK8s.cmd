@echo off
if not exist .env (
    echo [ERREUR] Fichier .env introuvable. Cree-le a partir du modele :  copy .env.example .env
    goto :end
)

rem Tous les objets du lab sont dans ce namespace (voir deploy/k8s/k8s-local.yml).
set NS=payment

echo [1/7] Selection du contexte Docker Desktop...
kubectl config use-context docker-desktop
if %errorlevel% neq 0 goto :error

echo [2/7] Build de l'image Docker locale...
docker build -t payment-gateway-lab:local .
if %errorlevel% neq 0 goto :error

echo [3/7] Import de l'image dans tous les nodes du cluster...
docker save payment-gateway-lab:local -o payment-gateway-lab.tar
if %errorlevel% neq 0 goto :error

rem Liste des nodes lue dans le cluster (1, 3 ou 5 nodes) : en mode kind, nom du node = nom du conteneur Docker.
rem Le ^= est obligatoire : dans un for /f, cmd prend "=" pour un separateur s'il n'est pas echappe.
for /f "delims=" %%n in ('kubectl get nodes --no-headers -o custom-columns^=:metadata.name') do (
    echo   -^> Import sur %%n...
    docker exec -i %%n ctr -n k8s.io images import - < payment-gateway-lab.tar
    if errorlevel 1 (
        del /f /q payment-gateway-lab.tar 2>nul
        goto :error
    )
)
del /f /q payment-gateway-lab.tar

echo [4/7] metrics-server (requis par le HorizontalPodAutoscaler)...
rem Docker Desktop ne l'installe pas, et le perd quand il recree le cluster : on l'applique a chaque fois (rejouable).
kubectl apply -f deploy/k8s/addons/metrics-server.yml
if %errorlevel% neq 0 goto :error

echo [5/7] Namespace %NS% et Secret depuis .env...
rem --dry-run=client -o yaml ^| apply : cree l'objet s'il n'existe pas, le met a jour sinon (rejouable).
rem Le namespace doit exister avant le Secret, et le Secret avant les pods qui le lisent.
kubectl create namespace %NS% --dry-run=client -o yaml | kubectl apply -f -
if %errorlevel% neq 0 goto :error
kubectl create secret generic payment-secrets -n %NS% --from-env-file=.env --dry-run=client -o yaml | kubectl apply -f -
if %errorlevel% neq 0 goto :error

echo [6/7] Deploiement dans Kubernetes...
kubectl apply -f deploy/k8s/k8s-local.yml
if %errorlevel% neq 0 goto :error
rem Restart de l'app : nouvelle image + Secret relu (un pod ne relit ses variables qu'au demarrage).
rem Postgres n'est pas redemarre : inutile, ses donnees sont sur le PVC postgres-data-postgres-0.
rem Attention : POSTGRES_USER / POSTGRES_PASSWORD ne sont lus qu'a l'initialisation d'un volume VIDE.
rem Si tu les changes dans .env, il faut repartir d'un volume neuf (efface toutes les donnees) :
rem   kubectl delete statefulset/postgres pvc/postgres-data-postgres-0 -n payment  puis relancer ce script.
kubectl rollout restart deployment/payment-app -n %NS%
if %errorlevel% neq 0 goto :error

echo [7/7] Attente du demarrage des pods...
rem 180 s : la startupProbe de Postgres tolere 150 s (initialisation d'un volume vide).
kubectl rollout status statefulset/postgres -n %NS% --timeout=180s
if %errorlevel% neq 0 goto :error
rem 300 s : 3 pods remplaces un par un, chacun avec jusqu'a 150 s de startupProbe.
kubectl rollout status deployment/payment-app -n %NS% --timeout=300s
if %errorlevel% neq 0 goto :error

echo.
rem Service de type LoadBalancer : Docker Desktop publie le port sur la machine, plus besoin de port-forward.
echo Application deployee sur http://localhost:8080
kubectl get pods,svc,hpa,pdb -n %NS% -o wide
goto :end

:error
echo.
echo [ERREUR] Echec a l'etape precedente (code %errorlevel%).

:end
echo.
pause
