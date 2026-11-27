-- Rôles de moindre privilège de payment_db. À exécuter UNE fois par environnement, hors Terraform, par un
-- administrateur (admin Entra du serveur, ou pgadmin avec PG-ADMIN-PASSWORD du coffre kv-...-adm), depuis le VNet
-- (runner self-hosted : règle NSG 5432 ouverte par runner_cidrs) :
--   psql "host=<fqdn> port=5432 dbname=payment_db user=pgadmin sslmode=require" -f 001-app-roles.sql
-- Le mot de passe de connexion vient de PGPASSFILE (fichier 0600, supprimé après usage), jamais de la ligne de
-- commande. Les deux mots de passe des rôles sont saisis par \prompt (non affichés, absents de l'historique et
-- de la liste des processus), générés juste avant (ex. openssl rand -base64 32) puis rangés dans Key Vault
-- (DB-USER / DB-PASSWORD, DB-MIGRATOR-USER / DB-MIGRATOR-PASSWORD), jamais dans git ni dans le state Terraform.
--
-- Cible passwordless : remplacer les mots de passe par l'auth Entra ID. Connecté en admin Entra sur la base
-- "postgres" :
--   SELECT * FROM pgaadauth_create_principal('id-payment-<env>-frc-app', false, false);
-- crée un rôle Postgres lié à l'identité managée de l'appli ; on lui donne ensuite les droits de payment_app
-- (GRANT payment_app TO "id-payment-<env>-frc-app"). L'appli se connecte alors avec un token Entra
-- (plugin JDBC azure-identity-extensions) et DB-PASSWORD disparaît.

\set ON_ERROR_STOP on
\prompt 'Mot de passe payment_migrator : ' migrator_password
\prompt 'Mot de passe payment_app : ' app_password

-- 0. Personne ne se connecte à la base par défaut : chaque rôle reçoit CONNECT explicitement.
REVOKE ALL ON DATABASE payment_db FROM PUBLIC;
-- Personne d'autre ne crée d'objet dans public (déjà le défaut depuis PostgreSQL 15, rendu explicite).
REVOKE CREATE ON SCHEMA public FROM PUBLIC;

-- 1. Migrateur : propriétaire des objets du schéma, utilisé par Flyway uniquement (DDL).
--    :'var' = valeur littérale correctement échappée (pas d'injection si le mot de passe contient une apostrophe).
CREATE ROLE payment_migrator LOGIN PASSWORD :'migrator_password';
GRANT CONNECT ON DATABASE payment_db TO payment_migrator;
GRANT USAGE, CREATE ON SCHEMA public TO payment_migrator;

-- 2. Appli : lecture / écriture des données, aucun DDL, aucun droit sur les autres bases.
CREATE ROLE payment_app LOGIN PASSWORD :'app_password';
GRANT CONNECT ON DATABASE payment_db TO payment_app;
GRANT USAGE ON SCHEMA public TO payment_app;

-- Tables déjà créées (si Flyway est passé avant ce script) ...
GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA public TO payment_app;
GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA public TO payment_app;
-- ... et tables futures créées par le migrateur.
-- PG16 : le créateur d'un rôle n'en est plus membre d'office, or ALTER DEFAULT PRIVILEGES FOR ROLE exige d'en être
-- membre. Appartenance temporaire, retirée juste après.
GRANT payment_migrator TO CURRENT_USER;
ALTER DEFAULT PRIVILEGES FOR ROLE payment_migrator IN SCHEMA public
    GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO payment_app;
ALTER DEFAULT PRIVILEGES FOR ROLE payment_migrator IN SCHEMA public
    GRANT USAGE, SELECT ON SEQUENCES TO payment_app;
REVOKE payment_migrator FROM CURRENT_USER;

-- 3. L'historique Flyway n'appartient qu'au migrateur : l'appli ne doit pas pouvoir le réécrire (ni le lire).
--    Si la table n'existe pas encore (premier passage avant Flyway), relancer cette ligne après la migration.
DO $$
BEGIN
    IF to_regclass('public.flyway_schema_history') IS NOT NULL THEN
        REVOKE ALL ON public.flyway_schema_history FROM payment_app;
    END IF;
END
$$;
