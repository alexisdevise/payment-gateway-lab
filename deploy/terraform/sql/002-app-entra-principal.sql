-- Passwordless (db_passwordless, chart postgres.auth=entra): Postgres role of the app managed identity
-- (id-payment-<env>-frc-app), which logs in with an Entra ID token instead of the payment_app password.
-- Run AFTER 001-app-roles.sql, outside Terraform, from the VNet, by a member of the server's Entra admin GROUP
-- (postgres_entra_admin_group), logged in under the group name with their own token (no stored password), over
-- verified TLS (Azure Database for PostgreSQL CA bundle, the same as the postgres-ca ConfigMap):
--   export PGPASSWORD="$(az account get-access-token --resource-type oss-rdbms --query accessToken -o tsv)"
--   psql "host=<fqdn> port=5432 dbname=postgres user=<group name> sslmode=verify-full sslrootcert=<CA bundle>" \
--     -v principal_name=<output app_identity_name> -v principal_oid=<output app_identity_principal_id> \
--     -f 002-app-entra-principal.sql
-- (The token lasts about 1 h and only lives in this shell session: unset PGPASSWORD afterwards.)
-- Re-runnable: step 1 is skipped if the role already exists.
--
-- Option -v disable_app_password=1 (step 4): payment_app becomes NOLOGIN without a password. Not needed if 001 ran
-- with -v passwordless=1 (payment_app already NOLOGIN). On an environment moving from password to Entra ID: first
-- 002 without the option, then helm upgrade (postgres.auth=entra), then, once the rollout is done, 002 with the
-- option; otherwise pods still in password mode lose the database before being replaced.
--
-- PG16 prerequisite: granting a role (GRANT payment_app TO ..., GRANT payment_migrator TO ...) or altering it
-- requires the ADMIN option on that role, which only its creator gets automatically. So run 001-app-roles.sql with
-- THIS SAME Entra admin group (not pgadmin); otherwise pgadmin must first run:
--   GRANT payment_app TO "<group name>" WITH ADMIN OPTION;
--   GRANT payment_migrator TO "<group name>" WITH ADMIN OPTION;
--
-- Design choice: the Entra role is a MEMBER of payment_app (GRANT payment_app TO ...) rather than getting copied
-- rights. payment_app stays the single definition of the app's rights, so the default privileges set by 001
-- (ALTER DEFAULT PRIVILEGES FOR ROLE payment_migrator ... TO payment_app) also apply to tables Flyway creates later.
-- The Flyway history is revoked from payment_app by the app's afterMigrate callback (db/callback) on every
-- migration; step 5 below is only a safety net.

\set ON_ERROR_STOP on

-- Mandatory variables: otherwise stop WITH AN ERROR (exit code 3 with ON_ERROR_STOP), not a silent \quit.
\if :{?principal_name}
\else
  DO $$ BEGIN RAISE EXCEPTION 'Missing variable: -v principal_name=<output app_identity_name>'; END $$;
\endif
\if :{?principal_oid}
\else
  DO $$ BEGIN RAISE EXCEPTION 'Missing variable: -v principal_oid=<output app_identity_principal_id>'; END $$;
\endif

-- 1. Postgres role bound to the Entra object id of the managed identity ('service'), neither admin nor MFA. The name
--    is the one the app presents (DB_USER = postgres.entra.principalName); the object id binds the role to THIS
--    identity (another identity with the same display name gets nothing). pgaadauth extension function, "postgres" db.
SELECT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = :'principal_name') AS principal_exists \gset
\if :principal_exists
  \echo 'Role already exists: step 1 skipped.'
\else
  SELECT * FROM pgaadauth_create_principal_with_oid(:'principal_name', :'principal_oid', 'service', false, false);
\endif

\connect payment_db

-- 2. ADMIN option on payment_app and payment_migrator (see the header): checked first, for a clear message.
DO $$
BEGIN
    IF NOT (pg_has_role(current_user, 'payment_app', 'MEMBER WITH ADMIN OPTION')
            AND pg_has_role(current_user, 'payment_migrator', 'MEMBER WITH ADMIN OPTION')) THEN
        RAISE EXCEPTION 'No ADMIN option on payment_app / payment_migrator for %: run 001-app-roles.sql as this group, or see the header of 002.', current_user;
    END IF;
END
$$;

-- 3. App rights through membership. INHERIT TRUE: payment_app rights apply without SET ROLE;
--    SET FALSE: the Entra role cannot become payment_app (the app does not need it). Idempotent.
GRANT payment_app TO :"principal_name" WITH INHERIT TRUE, SET FALSE;

-- 4. Optional, AFTER the rollout in entra mode: no more password login for payment_app.
\if :{?disable_app_password}
  ALTER ROLE payment_app NOLOGIN PASSWORD NULL;
\else
  \echo 'payment_app unchanged (use -v disable_app_password=1 after the entra rollout, see the header).'
\endif

-- 5. Safety net for the afterMigrate callback: Flyway history out of the app's reach. Temporary membership of
--    payment_migrator, the table owner (otherwise the REVOKE would be refused).
GRANT payment_migrator TO CURRENT_USER;
DO $$
BEGIN
    IF to_regclass('public.flyway_schema_history') IS NOT NULL THEN
        REVOKE ALL ON public.flyway_schema_history FROM payment_app;
    END IF;
END
$$;
REVOKE payment_migrator FROM CURRENT_USER;
