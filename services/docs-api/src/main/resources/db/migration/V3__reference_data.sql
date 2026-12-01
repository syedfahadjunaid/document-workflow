-- The tenants of the demo. Their ids are the tenant_id user attribute of the Keycloak demo users
-- (infra/keycloak/docflow-realm.json); a token whose tenant isn't listed here is refused (403).
INSERT INTO tenants (id, name) VALUES
    ('acme', 'Acme Corporation'),
    ('globex', 'Globex Inc.');
