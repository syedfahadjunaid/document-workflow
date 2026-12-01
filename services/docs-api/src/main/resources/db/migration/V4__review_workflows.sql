-- V4: review workflows (milestone 2). Versioned workflow definitions, review instances pinned to
-- the definition version they started with, one task per approver, an outbox for notifications,
-- and the notifications sent.
--
-- Same rules as V1: every tenant table has row-level security, composite (tenant_id, id) keys, and
-- column-level UPDATE grants; definitions are immutable (a change is a new version).

-- ---- documents: the version a review published ------------------------------------------------------

ALTER TABLE documents ADD COLUMN published_version_id BIGINT;
ALTER TABLE documents ADD CONSTRAINT documents_published_version_fk
    FOREIGN KEY (tenant_id, id, published_version_id) REFERENCES document_versions (tenant_id, document_id, id);
GRANT UPDATE (published_version_id) ON documents TO ${appRole};

-- The audit trail now also records reviews and workflow definitions.
ALTER TABLE audit_events DROP CONSTRAINT audit_events_entity_type_valid;
ALTER TABLE audit_events ADD CONSTRAINT audit_events_entity_type_valid
    CHECK (entity_type IN ('FOLDER', 'DOCUMENT', 'UPLOAD', 'REVIEW', 'WORKFLOW'));

-- ---- workflow definitions: versioned data, never edited ----------------------------------------------

CREATE TABLE workflow_definitions (
    id         BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id  TEXT        NOT NULL REFERENCES tenants (id),
    key        TEXT        NOT NULL,  -- stable name across versions, e.g. "policy-review"
    version    INT         NOT NULL,  -- 1, 2, 3... per key (trigger below)
    name       TEXT        NOT NULL,
    created_by TEXT        NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT workflow_definitions_tenant_id_uq UNIQUE (tenant_id, id),
    CONSTRAINT workflow_definitions_key_version_uq UNIQUE (tenant_id, key, version),
    CONSTRAINT workflow_definitions_key_format CHECK (key ~ '^[a-z][a-z0-9-]{1,49}$'),
    CONSTRAINT workflow_definitions_version_valid CHECK (version >= 1),
    CONSTRAINT workflow_definitions_name_valid CHECK (length(name) BETWEEN 1 AND 120 AND name = btrim(name))
);

-- The steps of one definition version. Approvers and escalation targets are rules, resolved to
-- people (through Keycloak) when a step starts: ROLE / GROUP / USER name a principal,
-- OWNER_MANAGER means "the document owner's manager" (their "manager" user attribute).
CREATE TABLE workflow_steps (
    tenant_id      TEXT    NOT NULL,
    definition_id  BIGINT  NOT NULL,
    number         INT     NOT NULL,
    name           TEXT    NOT NULL,
    approver_type  TEXT    NOT NULL,
    approver_value TEXT,
    mode           TEXT    NOT NULL,
    quorum         INT,
    due_in_minutes INT,             -- NULL: no deadline, never escalated
    escalate_type  TEXT,            -- NULL: escalate to the owner's manager, else the tenant admins
    escalate_value TEXT,
    PRIMARY KEY (definition_id, number),
    CONSTRAINT workflow_steps_definition_fk FOREIGN KEY (tenant_id, definition_id) REFERENCES workflow_definitions (tenant_id, id),
    CONSTRAINT workflow_steps_number_valid CHECK (number BETWEEN 1 AND 20),
    CONSTRAINT workflow_steps_name_valid CHECK (length(name) BETWEEN 1 AND 80 AND name = btrim(name)),
    CONSTRAINT workflow_steps_approver_type_valid CHECK (approver_type IN ('ROLE', 'GROUP', 'USER', 'OWNER_MANAGER')),
    CONSTRAINT workflow_steps_approver_shape CHECK ((approver_type = 'OWNER_MANAGER') = (approver_value IS NULL)),
    CONSTRAINT workflow_steps_mode_valid CHECK (mode IN ('ANY', 'ALL', 'QUORUM')),
    CONSTRAINT workflow_steps_quorum_shape CHECK ((mode = 'QUORUM') = (quorum IS NOT NULL) AND (quorum IS NULL OR quorum >= 1)),
    CONSTRAINT workflow_steps_due_valid CHECK (due_in_minutes IS NULL OR due_in_minutes BETWEEN 1 AND 43200),
    CONSTRAINT workflow_steps_escalate_type_valid CHECK (
        escalate_type IS NULL OR escalate_type IN ('ROLE', 'GROUP', 'USER', 'OWNER_MANAGER')),
    CONSTRAINT workflow_steps_escalate_shape CHECK (
        (escalate_type IS NULL AND escalate_value IS NULL)
        OR (escalate_type IS NOT NULL AND (escalate_type = 'OWNER_MANAGER') = (escalate_value IS NULL)))
);

-- ---- reviews and their tasks ------------------------------------------------------------------------

-- One review of one document version, pinned to one definition version: editing the definition
-- later never changes a review in flight. Mirrors com.docflow.workflow.engine.Model.ReviewStatus.
CREATE TABLE workflow_instances (
    id                     BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id              TEXT        NOT NULL REFERENCES tenants (id),
    document_id            BIGINT      NOT NULL,
    version_id             BIGINT      NOT NULL,  -- the document version under review
    definition_id          BIGINT      NOT NULL,
    status                 TEXT        NOT NULL,
    current_step           INT         NOT NULL DEFAULT 0,
    current_step_due_at    TIMESTAMPTZ,
    current_step_escalated BOOLEAN     NOT NULL DEFAULT FALSE,
    submitted_by           TEXT        NOT NULL,
    submitted_at           TIMESTAMPTZ NOT NULL,
    submit_comment         TEXT,
    finished_at            TIMESTAMPTZ,
    decided_by             TEXT,
    outcome_comment        TEXT,
    version                BIGINT      NOT NULL DEFAULT 0,
    CONSTRAINT workflow_instances_tenant_id_uq UNIQUE (tenant_id, id),
    CONSTRAINT workflow_instances_version_fk FOREIGN KEY (tenant_id, document_id, version_id)
        REFERENCES document_versions (tenant_id, document_id, id),
    CONSTRAINT workflow_instances_definition_fk FOREIGN KEY (tenant_id, definition_id)
        REFERENCES workflow_definitions (tenant_id, id),
    CONSTRAINT workflow_instances_status_valid CHECK (status IN ('IN_PROGRESS', 'APPROVED', 'REJECTED', 'CANCELLED')),
    CONSTRAINT workflow_instances_finished_shape CHECK ((status = 'IN_PROGRESS') = (finished_at IS NULL)),
    CONSTRAINT workflow_instances_comment_valid CHECK (
        (submit_comment IS NULL OR length(submit_comment) <= 2000) AND (outcome_comment IS NULL OR length(outcome_comment) <= 2000))
);
-- At most one review in progress per document.
CREATE UNIQUE INDEX workflow_instances_one_active_uq ON workflow_instances (tenant_id, document_id) WHERE status = 'IN_PROGRESS';
CREATE INDEX workflow_instances_document_idx ON workflow_instances (tenant_id, document_id, id DESC);
-- The escalation job's question: which active steps are overdue?
CREATE INDEX workflow_instances_due_idx ON workflow_instances (tenant_id, current_step_due_at)
    WHERE status = 'IN_PROGRESS' AND NOT current_step_escalated;

-- One task per approver per step. Mirrors Model.TaskKind and Model.TaskStatus.
CREATE TABLE step_tasks (
    id             BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id      TEXT        NOT NULL,
    instance_id    BIGINT      NOT NULL,
    step_number    INT         NOT NULL,
    assignee       TEXT        NOT NULL,
    kind           TEXT        NOT NULL,
    status         TEXT        NOT NULL,
    delegated_from BIGINT,             -- the task this one took over
    delegated_to   TEXT,               -- for a DELEGATED task: who took it over
    comment        TEXT,
    created_at     TIMESTAMPTZ NOT NULL,
    decided_at     TIMESTAMPTZ,
    version        BIGINT      NOT NULL DEFAULT 0,
    CONSTRAINT step_tasks_instance_id_uq UNIQUE (tenant_id, instance_id, id),
    CONSTRAINT step_tasks_instance_fk FOREIGN KEY (tenant_id, instance_id) REFERENCES workflow_instances (tenant_id, id),
    CONSTRAINT step_tasks_delegated_from_fk FOREIGN KEY (tenant_id, instance_id, delegated_from)
        REFERENCES step_tasks (tenant_id, instance_id, id),
    CONSTRAINT step_tasks_kind_valid CHECK (kind IN ('REGULAR', 'DELEGATED', 'ESCALATION')),
    CONSTRAINT step_tasks_status_valid CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED', 'DELEGATED', 'EXPIRED', 'CLOSED')),
    CONSTRAINT step_tasks_decided_shape CHECK ((status = 'PENDING') = (decided_at IS NULL)),
    CONSTRAINT step_tasks_delegated_shape CHECK ((status = 'DELEGATED') = (delegated_to IS NOT NULL)),
    CONSTRAINT step_tasks_origin_shape CHECK (
        (kind <> 'REGULAR' OR delegated_from IS NULL) AND (kind <> 'DELEGATED' OR delegated_from IS NOT NULL)),
    CONSTRAINT step_tasks_comment_valid CHECK (comment IS NULL OR length(comment) <= 2000)
);
-- A person has at most one open task per step.
CREATE UNIQUE INDEX step_tasks_one_open_uq ON step_tasks (instance_id, step_number, assignee) WHERE status = 'PENDING';
-- "My tasks".
CREATE INDEX step_tasks_inbox_idx ON step_tasks (tenant_id, assignee) WHERE status = 'PENDING';
CREATE INDEX step_tasks_instance_idx ON step_tasks (tenant_id, instance_id);

-- ---- notifications: what was sent, so a redelivered event never mails twice -----------------------------

CREATE TABLE notifications (
    id         BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id  TEXT        NOT NULL REFERENCES tenants (id),
    dedup_key  TEXT        NOT NULL,  -- e.g. "task-assigned:42"
    recipient  TEXT        NOT NULL,  -- username
    email      TEXT        NOT NULL,
    subject    TEXT        NOT NULL,
    sent_at    TIMESTAMPTZ NOT NULL,
    CONSTRAINT notifications_dedup_uq UNIQUE (tenant_id, dedup_key)
);

-- ---- the transactional outbox: Spring Modulith's event publication registry ---------------------------
-- Layout of spring-modulith-events-jdbc 2.2 (schema v2), created here so Flyway owns every table
-- (spring.modulith.events.jdbc.schema-initialization.enabled = false). Not tenant data: the events
-- carry their tenant, and listeners bind it.

CREATE TABLE event_publication (
    id                     UUID                     NOT NULL,
    listener_id            TEXT                     NOT NULL,
    event_type             TEXT                     NOT NULL,
    serialized_event       TEXT                     NOT NULL,
    publication_date       TIMESTAMP WITH TIME ZONE NOT NULL,
    completion_date        TIMESTAMP WITH TIME ZONE,
    status                 TEXT,
    completion_attempts    INT,
    last_resubmission_date TIMESTAMP WITH TIME ZONE,
    PRIMARY KEY (id)
);
CREATE INDEX event_publication_serialized_event_hash_idx ON event_publication USING hash (serialized_event);
CREATE INDEX event_publication_by_completion_date_idx ON event_publication (completion_date);

-- ---- database-enforced rules ----------------------------------------------------------------------------

-- Definitions are immutable data: a change is a new version.
CREATE TRIGGER workflow_definitions_append_only BEFORE UPDATE OR DELETE ON workflow_definitions
    FOR EACH ROW EXECUTE FUNCTION forbid_change();
CREATE TRIGGER workflow_steps_append_only BEFORE UPDATE OR DELETE ON workflow_steps
    FOR EACH ROW EXECUTE FUNCTION forbid_change();

-- Definition versions are consecutive per key (like document versions).
CREATE FUNCTION check_definition_version() RETURNS trigger
    LANGUAGE plpgsql SECURITY DEFINER SET search_path FROM CURRENT AS $$
DECLARE
    expected INT;
BEGIN
    SELECT COALESCE(MAX(version), 0) + 1 INTO expected
    FROM workflow_definitions WHERE tenant_id = NEW.tenant_id AND key = NEW.key;
    IF NEW.version <> expected THEN
        RAISE EXCEPTION 'workflow % would get version %, but the next version is %', NEW.key, NEW.version, expected
            USING ERRCODE = 'DF003';
    END IF;
    RETURN NEW;
END
$$;
CREATE TRIGGER workflow_definitions_version_sequence BEFORE INSERT ON workflow_definitions
    FOR EACH ROW EXECUTE FUNCTION check_definition_version();

-- Reviews and tasks are history: never deleted. A task is decided exactly once.
CREATE TRIGGER workflow_instances_no_delete BEFORE DELETE ON workflow_instances
    FOR EACH ROW EXECUTE FUNCTION forbid_change();
CREATE FUNCTION check_task_decided_once() RETURNS trigger
    LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'step_tasks are history: DELETE refused' USING ERRCODE = 'DF000';
    END IF;
    IF OLD.status <> 'PENDING' THEN
        RAISE EXCEPTION 'task % is already %: it can''t change any more', OLD.id, OLD.status USING ERRCODE = 'DF004';
    END IF;
    RETURN NEW;
END
$$;
CREATE TRIGGER step_tasks_decided_once BEFORE UPDATE OR DELETE ON step_tasks
    FOR EACH ROW EXECUTE FUNCTION check_task_decided_once();

-- ---- row-level security ---------------------------------------------------------------------------------

ALTER TABLE workflow_definitions ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON workflow_definitions
    USING (tenant_id = current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id = current_setting('app.tenant_id', true));

ALTER TABLE workflow_steps ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON workflow_steps
    USING (tenant_id = current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id = current_setting('app.tenant_id', true));

ALTER TABLE workflow_instances ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON workflow_instances
    USING (tenant_id = current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id = current_setting('app.tenant_id', true));

ALTER TABLE step_tasks ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON step_tasks
    USING (tenant_id = current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id = current_setting('app.tenant_id', true));

ALTER TABLE notifications ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON notifications
    USING (tenant_id = current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id = current_setting('app.tenant_id', true));

-- ---- privileges -----------------------------------------------------------------------------------------

GRANT SELECT, INSERT ON workflow_definitions, workflow_steps TO ${appRole};
GRANT SELECT, INSERT ON workflow_instances TO ${appRole};
GRANT UPDATE (status, current_step, current_step_due_at, current_step_escalated, finished_at, decided_by, outcome_comment,
              version) ON workflow_instances TO ${appRole};
GRANT SELECT, INSERT ON step_tasks TO ${appRole};
GRANT UPDATE (status, delegated_to, comment, decided_at, version) ON step_tasks TO ${appRole};
GRANT SELECT, INSERT ON notifications TO ${appRole};
GRANT SELECT, INSERT, UPDATE, DELETE ON event_publication TO ${appRole};
