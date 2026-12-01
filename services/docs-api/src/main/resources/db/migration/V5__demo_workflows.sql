-- The demo tenants' first workflow definitions (version 1). Like the tenants (V3), they match the
-- Keycloak demo realm: groups "legal" and "finance", roles DIRECTOR and ADMIN, and the "manager"
-- user attribute. Admins publish new versions through the API.

-- (The NULLs are typed: in a UNION, a bare NULL in the first branch would be taken as text.)

-- Acme: legal reviews (any one lawyer decides), then every director signs off within 48 hours;
-- if they don't, the tenant admins decide in their place.
WITH definition AS (
    INSERT INTO workflow_definitions (tenant_id, key, version, name, created_by, created_at)
    VALUES ('acme', 'policy-review', 1, 'Policy review', 'system', now())
    RETURNING id
)
INSERT INTO workflow_steps (tenant_id, definition_id, number, name, approver_type, approver_value, mode, quorum,
                            due_in_minutes, escalate_type, escalate_value)
SELECT 'acme', id, 1, 'Legal review', 'GROUP', 'legal', 'ANY', NULL::int, NULL::int, NULL::text, NULL::text FROM definition
UNION ALL
SELECT 'acme', id, 2, 'Director sign-off', 'ROLE', 'DIRECTOR', 'ALL', NULL, 2880, 'ROLE', 'ADMIN' FROM definition;

-- Globex: the author's manager approves.
WITH definition AS (
    INSERT INTO workflow_definitions (tenant_id, key, version, name, created_by, created_at)
    VALUES ('globex', 'manager-approval', 1, 'Manager approval', 'system', now())
    RETURNING id
)
INSERT INTO workflow_steps (tenant_id, definition_id, number, name, approver_type, approver_value, mode, quorum,
                            due_in_minutes, escalate_type, escalate_value)
SELECT 'globex', id, 1, 'Manager approval', 'OWNER_MANAGER', NULL::text, 'ANY', NULL::int, NULL::int, NULL::text, NULL::text
FROM definition;
