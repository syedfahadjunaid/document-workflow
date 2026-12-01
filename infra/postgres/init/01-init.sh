#!/bin/sh
# Runs once, the first time the Postgres volume is created.
#
# Least privilege, two logins for the API plus one for Keycloak:
#   docflow_owner -> owns schema "docflow" and runs the Flyway migrations (DDL, triggers, policies).
#                    As the tables' owner it is not subject to row-level security.
#   docflow_app   -> what the running API uses. The migrations grant it only what it needs: no DDL,
#                    SELECT + INSERT on document versions, blobs and the audit trail (never UPDATE or
#                    DELETE), and it only ever sees the rows of the tenant its transaction is set to
#                    (row-level security policies on every tenant table).
#   keycloak      -> owns database "keycloak"
set -eu

psql -v ON_ERROR_STOP=1 \
     --username "$POSTGRES_USER" \
     --dbname "$POSTGRES_DB" \
     -v owner_pw="$DB_OWNER_PASSWORD" \
     -v app_pw="$DB_APP_PASSWORD" \
     -v kc_pw="$KEYCLOAK_DB_PASSWORD" <<'EOSQL'
-- :'name' makes psql quote the value safely as a SQL literal
CREATE ROLE docflow_owner LOGIN PASSWORD :'owner_pw';
-- NOBYPASSRLS is the default; spelled out because the whole tenant isolation design relies on it.
CREATE ROLE docflow_app   LOGIN NOBYPASSRLS PASSWORD :'app_pw';
CREATE ROLE keycloak      LOGIN PASSWORD :'kc_pw';

CREATE DATABASE keycloak OWNER keycloak;
REVOKE CONNECT ON DATABASE keycloak FROM PUBLIC;

REVOKE CONNECT ON DATABASE docflow FROM PUBLIC;
GRANT  CONNECT ON DATABASE docflow TO docflow_owner, docflow_app;

CREATE SCHEMA docflow AUTHORIZATION docflow_owner;
GRANT USAGE ON SCHEMA docflow TO docflow_app;

ALTER ROLE docflow_owner SET search_path = docflow;
ALTER ROLE docflow_app   SET search_path = docflow;
EOSQL
