-- Least-privilege roles for payment_db. Run ONCE per environment, outside Terraform, by an admin that OWNS the
-- payment_db database (or is a member of the owning role, check with \l payment_db: otherwise the REVOKE on the
-- database is only a WARNING, hence the check in step 0), from the VNet (self-hosted runner: NSG rule 5432 opened
-- by runner_cidrs), over verified TLS (Azure CA bundle, the one in postgres-ca):
--   psql "host=<fqdn> port=5432 dbname=payment_db user=<Entra admin group> sslmode=verify-full sslrootcert=<CA bundle>" \
--     [-v passwordless=1] -f 001-app-roles.sql
-- The login password comes from PGPASSFILE (0600 file, deleted afterwards), never from the command line. The two
-- role passwords are typed at \prompt (not echoed, absent from the shell history and the process list), generated
-- just before (e.g. openssl rand -base64 32) and then stored in Key Vault (DB-USER / DB-PASSWORD,
-- DB-MIGRATOR-USER / DB-MIGRATOR-PASSWORD), never in git or in the Terraform state.
--
-- Passwordless (db_passwordless, the Azure default): -v passwordless=1, run as the server's Entra admin GROUP (not
-- pgadmin), then 002-app-entra-principal.sql. payment_app is created NOLOGIN without a password (nothing to type):
-- just a group of rights that the app's Entra role joins. Only DB-MIGRATOR-USER / DB-MIGRATOR-PASSWORD then go to
-- Key Vault.

\set ON_ERROR_STOP on
\prompt 'payment_migrator password: ' migrator_password
\if :{?passwordless}
\else
\prompt 'payment_app password: ' app_password
\endif

-- 0. Nobody connects to the database by default: each role gets CONNECT explicitly.
REVOKE ALL ON DATABASE payment_db FROM PUBLIC;
-- A REVOKE by a non-owner is only a WARNING: check that it really happened. datacl NULL = default rights (PUBLIC has
-- CONNECT and TEMP); grantee 0 = PUBLIC in aclexplode.
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_database WHERE datname = 'payment_db' AND datacl IS NULL)
       OR EXISTS (SELECT 1 FROM pg_database d, aclexplode(d.datacl) a WHERE d.datname = 'payment_db' AND a.grantee = 0) THEN
        RAISE EXCEPTION 'PUBLIC still has rights on payment_db: REVOKE ignored, run 001 as the database owner (%).',
            (SELECT pg_get_userbyid(datdba) FROM pg_database WHERE datname = 'payment_db');
    END IF;
END
$$;
-- Nobody else creates objects in public (already the default since PostgreSQL 15, made explicit).
REVOKE CREATE ON SCHEMA public FROM PUBLIC;

-- 1. Migrator: owns the schema objects, used by Flyway only (DDL).
--    :'var' = properly escaped literal (no injection if the password contains a quote).
CREATE ROLE payment_migrator LOGIN PASSWORD :'migrator_password';
GRANT CONNECT ON DATABASE payment_db TO payment_migrator;
GRANT USAGE, CREATE ON SCHEMA public TO payment_migrator;

-- 2. App: reads / writes data, no DDL, no right on other databases.
\if :{?passwordless}
CREATE ROLE payment_app NOLOGIN; -- group of rights: the app logs in through Entra ID (002)
\else
CREATE ROLE payment_app LOGIN PASSWORD :'app_password';
\endif
GRANT CONNECT ON DATABASE payment_db TO payment_app;
GRANT USAGE ON SCHEMA public TO payment_app;

-- Tables that already exist (if Flyway ran before this script) ...
GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA public TO payment_app;
GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA public TO payment_app;
-- ... and future tables created by the migrator.
-- PG16: a role's creator is no longer a member of it automatically, and ALTER DEFAULT PRIVILEGES FOR ROLE requires
-- membership. Temporary membership, removed right after.
GRANT payment_migrator TO CURRENT_USER;
ALTER DEFAULT PRIVILEGES FOR ROLE payment_migrator IN SCHEMA public
    GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO payment_app;
ALTER DEFAULT PRIVILEGES FOR ROLE payment_migrator IN SCHEMA public
    GRANT USAGE, SELECT ON SEQUENCES TO payment_app;

-- 3. The Flyway history belongs to the migrator only: the app must not be able to rewrite (or read) it.
--    The default privileges above grant it to payment_app as soon as Flyway creates it, so they are revoked. Still a
--    member of payment_migrator (the table owner), otherwise REVOKE is refused (permission denied).
--    If the table does not exist yet (first run before Flyway), re-run this block after the migration (002 does).
DO $$
BEGIN
    IF to_regclass('public.flyway_schema_history') IS NOT NULL THEN
        REVOKE ALL ON public.flyway_schema_history FROM payment_app;
    END IF;
END
$$;
REVOKE payment_migrator FROM CURRENT_USER;
