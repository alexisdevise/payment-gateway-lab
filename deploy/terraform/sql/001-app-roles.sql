-- Rôles de moindre privilège de payment_db. À exécuter UNE fois par environnement, hors Terraform, par un
-- administrateur PROPRIÉTAIRE de la base payment_db (ou membre du rôle propriétaire, à vérifier par \l payment_db :
-- sinon le REVOKE sur la base n'est qu'un WARNING, d'où la vérification de l'étape 0), depuis le VNet (runner
-- self-hosted : règle NSG 5432 ouverte par runner_cidrs), en TLS vérifié (bundle des CA Azure, celui de postgres-ca) :
--   psql "host=<fqdn> port=5432 dbname=payment_db user=<groupe admin Entra> sslmode=verify-full sslrootcert=<bundle CA>" \
--     [-v passwordless=1] -f 001-app-roles.sql
-- Le mot de passe de connexion vient de PGPASSFILE (fichier 0600, supprimé après usage), jamais de la ligne de
-- commande. Les deux mots de passe des rôles sont saisis par \prompt (non affichés, absents de l'historique et
-- de la liste des processus), générés juste avant (ex. openssl rand -base64 32) puis rangés dans Key Vault
-- (DB-USER / DB-PASSWORD, DB-MIGRATOR-USER / DB-MIGRATOR-PASSWORD), jamais dans git ni dans le state Terraform.
--
-- Passwordless (db_passwordless, défaut sur Azure) : -v passwordless=1, exécuté avec le GROUPE administrateur Entra
-- du serveur (pas pgadmin), puis 002-app-entra-principal.sql. payment_app est créé NOLOGIN, sans mot de passe (aucune
-- saisie) : un simple groupe de droits dont le rôle Entra de l'appli devient membre. Seuls DB-MIGRATOR-USER /
-- DB-MIGRATOR-PASSWORD vont alors dans Key Vault.

\set ON_ERROR_STOP on
\prompt 'Mot de passe payment_migrator : ' migrator_password
\if :{?passwordless}
\else
\prompt 'Mot de passe payment_app : ' app_password
\endif

-- 0. Personne ne se connecte à la base par défaut : chaque rôle reçoit CONNECT explicitement.
REVOKE ALL ON DATABASE payment_db FROM PUBLIC;
-- Un REVOKE par un non-propriétaire n'est qu'un WARNING : vérifier qu'il a vraiment eu lieu. datacl NULL = droits
-- par défaut (PUBLIC a CONNECT et TEMP) ; grantee 0 = PUBLIC dans aclexplode.
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_database WHERE datname = 'payment_db' AND datacl IS NULL)
       OR EXISTS (SELECT 1 FROM pg_database d, aclexplode(d.datacl) a WHERE d.datname = 'payment_db' AND a.grantee = 0) THEN
        RAISE EXCEPTION 'PUBLIC a encore des droits sur payment_db : REVOKE ignoré, exécuter 001 avec le propriétaire de la base (%).',
            (SELECT pg_get_userbyid(datdba) FROM pg_database WHERE datname = 'payment_db');
    END IF;
END
$$;
-- Personne d'autre ne crée d'objet dans public (déjà le défaut depuis PostgreSQL 15, rendu explicite).
REVOKE CREATE ON SCHEMA public FROM PUBLIC;

-- 1. Migrateur : propriétaire des objets du schéma, utilisé par Flyway uniquement (DDL).
--    :'var' = valeur littérale correctement échappée (pas d'injection si le mot de passe contient une apostrophe).
CREATE ROLE payment_migrator LOGIN PASSWORD :'migrator_password';
GRANT CONNECT ON DATABASE payment_db TO payment_migrator;
GRANT USAGE, CREATE ON SCHEMA public TO payment_migrator;

-- 2. Appli : lecture / écriture des données, aucun DDL, aucun droit sur les autres bases.
\if :{?passwordless}
CREATE ROLE payment_app NOLOGIN; -- groupe de droits : l'appli se connecte en Entra ID (002)
\else
CREATE ROLE payment_app LOGIN PASSWORD :'app_password';
\endif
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

-- 3. L'historique Flyway n'appartient qu'au migrateur : l'appli ne doit pas pouvoir le réécrire (ni le lire).
--    Les droits par défaut ci-dessus le donnent à payment_app dès que Flyway le crée : on les retire. Encore membre
--    de payment_migrator (propriétaire de la table) : sinon REVOKE est refusé (permission denied).
--    Si la table n'existe pas encore (premier passage avant Flyway), relancer ce bloc après la migration (002 le fait).
DO $$
BEGIN
    IF to_regclass('public.flyway_schema_history') IS NOT NULL THEN
        REVOKE ALL ON public.flyway_schema_history FROM payment_app;
    END IF;
END
$$;
REVOKE payment_migrator FROM CURRENT_USER;
