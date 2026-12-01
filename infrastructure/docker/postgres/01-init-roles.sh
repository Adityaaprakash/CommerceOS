#!/usr/bin/env sh
# PostgreSQL instance role, database privilege, and schema bootstrap.
# Executed once by the bootstrap administrator (`$POSTGRES_USER`) via /docker-entrypoint-initdb.d
# on fresh volume initialization, and executed identically inside Testcontainers integration tests.

set -eu

DB_NAME="${POSTGRES_DB:?POSTGRES_DB must be set}"
MIGRATION_USER="${COMMERCEOS_MIGRATION_USER:-migration_owner}"
MIGRATION_PW="${COMMERCEOS_MIGRATION_PASSWORD:?COMMERCEOS_MIGRATION_PASSWORD must be set}"
RUNTIME_USER="${COMMERCEOS_RUNTIME_USER:-app_runtime}"
RUNTIME_PW="${COMMERCEOS_RUNTIME_PASSWORD:?COMMERCEOS_RUNTIME_PASSWORD must be set}"
LOOKUP_USER="${COMMERCEOS_LOOKUP_USER:-rls_lookup_owner}"

psql -v ON_ERROR_STOP=1 \
  --username "${POSTGRES_USER}" \
  --dbname "${DB_NAME}" \
  -v db_name="${DB_NAME}" \
  -v migration_user="${MIGRATION_USER}" \
  -v migration_pw="${MIGRATION_PW}" \
  -v runtime_user="${RUNTIME_USER}" \
  -v runtime_pw="${RUNTIME_PW}" \
  -v lookup_user="${LOOKUP_USER}" <<'EOSQL'
-- 1. Provision isolated PostgreSQL roles without SUPERUSER, BYPASSRLS, CREATEDB, CREATEROLE, or REPLICATION.
SELECT format(
  'CREATE ROLE %I WITH LOGIN PASSWORD %L NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS NOINHERIT',
  :'migration_user', :'migration_pw'
)
WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = :'migration_user')
\gexec

SELECT format(
  'CREATE ROLE %I WITH LOGIN PASSWORD %L NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS NOINHERIT',
  :'runtime_user', :'runtime_pw'
)
WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = :'runtime_user')
\gexec

SELECT format(
  'CREATE ROLE %I WITH NOLOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS NOINHERIT',
  :'lookup_user'
)
WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = :'lookup_user')
\gexec

-- 2. Lock down PUBLIC privileges on database and public schema before granting least privilege.
SELECT format('REVOKE ALL ON DATABASE %I FROM PUBLIC', :'db_name') \gexec
REVOKE ALL ON SCHEMA public FROM PUBLIC;

-- 3. Transfer application schema ownership to migration_owner (never bootstrap admin or app_runtime).
SELECT format('ALTER SCHEMA public OWNER TO %I', :'migration_user') \gexec

-- 4. Grant minimal database and schema privileges per role boundary.
SELECT format('GRANT CONNECT, CREATE ON DATABASE %I TO %I', :'db_name', :'migration_user') \gexec
SELECT format('GRANT CONNECT ON DATABASE %I TO %I', :'db_name', :'runtime_user') \gexec

SELECT format('GRANT USAGE, CREATE ON SCHEMA public TO %I, %I', :'migration_user', :'lookup_user') \gexec
SELECT format('GRANT USAGE ON SCHEMA public TO %I', :'runtime_user') \gexec

-- 5. Allow migration_owner (only explicitly via SET ROLE, NOINHERIT) to create Phase 2B
-- SECURITY DEFINER lookup functions owned by rls_lookup_owner without needing SUPERUSER.
-- app_runtime receives NO membership in migration_owner, rls_lookup_owner, or bootstrap admin.
SELECT format('GRANT %I TO %I WITH INHERIT FALSE', :'lookup_user', :'migration_user') \gexec

-- 6. Enforce UTC timezone and safe explicit search_path defaults.
SELECT format('ALTER DATABASE %I SET timezone TO %L', :'db_name', 'UTC') \gexec
SELECT format('ALTER ROLE %I SET timezone TO %L', :'migration_user', 'UTC') \gexec
SELECT format('ALTER ROLE %I SET timezone TO %L', :'runtime_user', 'UTC') \gexec
SELECT format('ALTER ROLE %I SET search_path TO public', :'migration_user') \gexec
SELECT format('ALTER ROLE %I SET search_path TO public', :'runtime_user') \gexec
EOSQL
