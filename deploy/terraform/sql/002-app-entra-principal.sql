-- Passwordless (db_passwordless, chart postgres.auth=entra) : rôle Postgres de l'identité managée de l'appli
-- (id-payment-<env>-frc-app), qui se connecte avec un token Entra ID au lieu du mot de passe de payment_app.
-- À exécuter APRÈS 001-app-roles.sql, hors Terraform, depuis le VNet, par un membre du GROUPE administrateur Entra du
-- serveur (postgres_entra_admin_group), connecté sous le nom du groupe avec son propre token (aucun mot de passe
-- stocké), en TLS vérifié (bundle des CA d'Azure Database for PostgreSQL, le même que la ConfigMap postgres-ca) :
--   export PGPASSWORD="$(az account get-access-token --resource-type oss-rdbms --query accessToken -o tsv)"
--   psql "host=<fqdn> port=5432 dbname=postgres user=<nom du groupe> sslmode=verify-full sslrootcert=<bundle CA>" \
--     -v principal_name=<output app_identity_name> -v principal_oid=<output app_identity_principal_id> \
--     -f 002-app-entra-principal.sql
-- (token valable environ 1 h, variable de la seule session du shell : unset PGPASSWORD après usage.)
-- Rejouable : l'étape 1 est sautée si le rôle existe déjà.
--
-- Option -v disable_app_password=1 (étape 4) : payment_app devient NOLOGIN sans mot de passe. Inutile si 001 a été
-- exécuté avec -v passwordless=1 (payment_app déjà NOLOGIN). Sur un environnement qui passe du mot de passe à
-- Entra ID : d'abord 002 sans l'option, puis helm upgrade (postgres.auth=entra), puis, rollout terminé, 002 avec
-- l'option : sinon les pods encore en mode password perdent la base avant d'être remplacés.
--
-- Prérequis PG16 : accorder un rôle (GRANT payment_app TO ..., GRANT payment_migrator TO ...) ou le modifier exige
-- l'option ADMIN sur ce rôle, que seul son créateur reçoit d'office. Exécuter donc 001-app-roles.sql avec CE MÊME
-- groupe administrateur Entra (pas avec pgadmin) ; sinon, pgadmin doit d'abord exécuter :
--   GRANT payment_app TO "<nom du groupe>" WITH ADMIN OPTION;
--   GRANT payment_migrator TO "<nom du groupe>" WITH ADMIN OPTION;
--
-- Choix : le rôle Entra est MEMBRE de payment_app (GRANT payment_app TO ...) plutôt que de recevoir des droits
-- recopiés. payment_app reste l'unique définition des droits de l'appli : les droits par défaut posés par 001
-- (ALTER DEFAULT PRIVILEGES FOR ROLE payment_migrator ... TO payment_app) s'appliquent donc aussi aux tables que
-- Flyway créera plus tard. L'historique Flyway est retiré à payment_app par le callback afterMigrate de l'appli
-- (db/callback), à chaque migration ; l'étape 5 ci-dessous n'est qu'une sauvegarde.

\set ON_ERROR_STOP on

-- Variables obligatoires : sinon arrêt EN ERREUR (code de sortie 3 avec ON_ERROR_STOP), pas un \quit silencieux.
\if :{?principal_name}
\else
  DO $$ BEGIN RAISE EXCEPTION 'Variable manquante : -v principal_name=<output app_identity_name>'; END $$;
\endif
\if :{?principal_oid}
\else
  DO $$ BEGIN RAISE EXCEPTION 'Variable manquante : -v principal_oid=<output app_identity_principal_id>'; END $$;
\endif

-- 1. Rôle Postgres lié à l'object id Entra de l'identité managée ('service'), ni admin ni MFA. Le nom est celui que
--    l'appli présente (DB_USER = postgres.entra.principalName) ; l'object id lie le rôle à CETTE identité (une autre
--    identité du même nom affiché n'obtiendrait rien). Fonction de l'extension pgaadauth, base "postgres".
SELECT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = :'principal_name') AS principal_exists \gset
\if :principal_exists
  \echo 'Rôle déjà présent : étape 1 sautée.'
\else
  SELECT * FROM pgaadauth_create_principal_with_oid(:'principal_name', :'principal_oid', 'service', false, false);
\endif

\connect payment_db

-- 2. Option ADMIN sur payment_app et payment_migrator (voir l'en-tête) : vérifiée d'abord, pour un message clair.
DO $$
BEGIN
    IF NOT (pg_has_role(current_user, 'payment_app', 'MEMBER WITH ADMIN OPTION')
            AND pg_has_role(current_user, 'payment_migrator', 'MEMBER WITH ADMIN OPTION')) THEN
        RAISE EXCEPTION 'Pas d''option ADMIN sur payment_app / payment_migrator pour % : exécuter 001-app-roles.sql avec ce groupe, ou voir l''en-tête de 002.', current_user;
    END IF;
END
$$;

-- 3. Droits de l'appli par appartenance. INHERIT TRUE : les droits de payment_app s'appliquent sans SET ROLE ;
--    SET FALSE : le rôle Entra ne peut pas devenir payment_app (inutile à l'appli). Idempotent.
GRANT payment_app TO :"principal_name" WITH INHERIT TRUE, SET FALSE;

-- 4. Optionnel, APRÈS le rollout en mode entra : plus de connexion par mot de passe pour payment_app.
\if :{?disable_app_password}
  ALTER ROLE payment_app NOLOGIN PASSWORD NULL;
\else
  \echo 'payment_app inchangé (option -v disable_app_password=1 après le rollout entra, voir l en-tête).'
\endif

-- 5. Sauvegarde du callback afterMigrate : historique Flyway hors de portée de l'appli. Appartenance temporaire à
--    payment_migrator, propriétaire de la table (sinon le REVOKE serait refusé).
GRANT payment_migrator TO CURRENT_USER;
DO $$
BEGIN
    IF to_regclass('public.flyway_schema_history') IS NOT NULL THEN
        REVOKE ALL ON public.flyway_schema_history FROM payment_app;
    END IF;
END
$$;
REVOKE payment_migrator FROM CURRENT_USER;
