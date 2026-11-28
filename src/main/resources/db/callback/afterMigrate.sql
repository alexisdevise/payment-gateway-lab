-- Flyway callback, run after EVERY migrate (also when nothing is pending), as the migration role (payment_migrator
-- on Azure: owner of the history table, so the REVOKE cannot be silently ignored).
-- The default privileges of deploy/terraform/sql/001-app-roles.sql give payment_app DML on every table that
-- payment_migrator creates, flyway_schema_history included: the app must neither read nor rewrite the history.
-- No-op when the role does not exist (local profile, tests). 001 / 002 keep the same REVOKE as a backup.
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'payment_app') THEN
        REVOKE ALL ON TABLE flyway_schema_history FROM payment_app;
    END IF;
END
$$;
