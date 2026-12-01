-- Test database roles, like infra/postgres/init/01-init.sh does in Docker Compose:
-- Flyway runs as the container superuser (the schema owner), the app as docflow_app, which is
-- subject to row-level security exactly as in production.
CREATE ROLE docflow_app LOGIN NOBYPASSRLS PASSWORD 'docflow-app-test';
ALTER ROLE docflow_app SET search_path = docflow;
