-- V1: the document store. Folders with access lists, documents with immutable, content-addressed
-- versions, uploads in flight, and an append-only audit trail; every row belongs to one tenant.
--
-- Three layers keep tenants apart, from the inside out:
--   1. Row-level security: every tenant table has a policy "tenant_id = the tenant this transaction
--      is set to" (app.tenant_id, set by the API at the start of each transaction). The app's login
--      (${appRole}) doesn't own the tables, so the policies always apply to it, native SQL included.
--      With no tenant set, it sees nothing: the failure mode is "empty", never "everything".
--   2. Composite foreign keys (tenant_id, id): a document can only live in a folder of its own
--      tenant, a version only belongs to a document of its own tenant, and so on.
--   3. Hibernate's @TenantId on the entities (filters and fills in tenant_id in the application).
--
-- Immutability: versions, blobs and audit events can be inserted, never changed. Triggers refuse
-- UPDATE, DELETE and TRUNCATE, and the app's login has no UPDATE or DELETE privilege on them either.
-- Mutable tables get column-level UPDATE grants, so e.g. a document's owner or folder can't change.

CREATE TABLE tenants (
    id   TEXT PRIMARY KEY CONSTRAINT tenants_id_format CHECK (id ~ '^[a-z][a-z0-9-]{1,39}$'),
    name TEXT NOT NULL CONSTRAINT tenants_name_valid CHECK (length(btrim(name)) BETWEEN 1 AND 120)
);

-- ---- folders and their access lists -------------------------------------------------------------

CREATE TABLE folders (
    id          BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id   TEXT        NOT NULL REFERENCES tenants (id),
    parent_id   BIGINT,                         -- NULL: a root folder. Fixed at creation (no moves yet).
    name        TEXT        NOT NULL,
    -- TRUE: the parent's access list applies here too (and the grandparent's, while they inherit).
    -- FALSE: only this folder's own entries count; nothing from above leaks in.
    inherit_acl BOOLEAN     NOT NULL DEFAULT TRUE,
    created_by  TEXT        NOT NULL,
    created_at  TIMESTAMPTZ NOT NULL,
    updated_by  TEXT        NOT NULL,
    updated_at  TIMESTAMPTZ NOT NULL,
    version     BIGINT      NOT NULL DEFAULT 0, -- optimistic locking (renames, access list changes)
    CONSTRAINT folders_tenant_id_uq UNIQUE (tenant_id, id),
    CONSTRAINT folders_parent_fk FOREIGN KEY (tenant_id, parent_id) REFERENCES folders (tenant_id, id),
    CONSTRAINT folders_not_own_parent CHECK (parent_id IS NULL OR parent_id <> id),
    CONSTRAINT folders_name_valid CHECK (
        length(name) BETWEEN 1 AND 120 AND name = btrim(name) AND name !~ '[/\\[:cntrl:]]')
);
-- Sibling names are unique, ignoring case (root folders are siblings of each other).
CREATE UNIQUE INDEX folders_sibling_name_uq ON folders (tenant_id, COALESCE(parent_id, 0), lower(name));
CREATE INDEX folders_parent_idx ON folders (tenant_id, parent_id);

-- Who may do what in a folder. A principal is a user (Keycloak username), a group (Keycloak group
-- name, from the token's "groups" claim) or a realm role. Permissions are ordered:
-- VIEW (see, download) < EDIT (upload, rename, archive) < MANAGE (subfolders, this access list).
CREATE TABLE folder_acl (
    tenant_id      TEXT        NOT NULL,
    folder_id      BIGINT      NOT NULL,
    principal_type TEXT        NOT NULL,
    principal      TEXT        NOT NULL,
    permission     TEXT        NOT NULL,
    granted_by     TEXT        NOT NULL,
    granted_at     TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (tenant_id, folder_id, principal_type, principal),
    CONSTRAINT folder_acl_folder_fk FOREIGN KEY (tenant_id, folder_id) REFERENCES folders (tenant_id, id),
    CONSTRAINT folder_acl_type_valid CHECK (principal_type IN ('USER', 'GROUP', 'ROLE')),
    CONSTRAINT folder_acl_principal_valid CHECK (length(principal) BETWEEN 1 AND 100 AND principal = btrim(principal)),
    CONSTRAINT folder_acl_permission_valid CHECK (permission IN ('VIEW', 'EDIT', 'MANAGE'))
);

-- ---- file contents: content-addressed blobs -------------------------------------------------------

-- One row per distinct file content per tenant. The object key is derived from the SHA-256 of the
-- bytes, so an identical upload is stored once. Deduplication is per tenant on purpose: across
-- tenants, "your upload was skipped because the file already exists" would tell one tenant what
-- another one stores.
CREATE TABLE blobs (
    tenant_id  TEXT        NOT NULL REFERENCES tenants (id),
    sha256     TEXT        NOT NULL,
    size_bytes BIGINT      NOT NULL,
    object_key TEXT        NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (tenant_id, sha256),
    CONSTRAINT blobs_size_uq UNIQUE (tenant_id, sha256, size_bytes),  -- target of document_versions' FK
    CONSTRAINT blobs_object_key_uq UNIQUE (object_key),
    CONSTRAINT blobs_sha256_format CHECK (sha256 ~ '^[0-9a-f]{64}$'),
    CONSTRAINT blobs_size_valid CHECK (size_bytes > 0),
    CONSTRAINT blobs_object_key_shape CHECK (object_key = tenant_id || '/blobs/' || sha256)
);

-- ---- documents, uploads and versions -------------------------------------------------------------

CREATE TABLE documents (
    id                 BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id          TEXT        NOT NULL REFERENCES tenants (id),
    folder_id          BIGINT      NOT NULL,
    title              TEXT        NOT NULL,
    owner              TEXT        NOT NULL,  -- who created it; fixed
    status             TEXT        NOT NULL,
    current_version_id BIGINT,                -- the newest version (set in the same transaction as the first)
    created_by         TEXT        NOT NULL,
    created_at         TIMESTAMPTZ NOT NULL,
    updated_by         TEXT        NOT NULL,
    updated_at         TIMESTAMPTZ NOT NULL,
    version            BIGINT      NOT NULL DEFAULT 0,
    CONSTRAINT documents_tenant_id_uq UNIQUE (tenant_id, id),
    CONSTRAINT documents_folder_fk FOREIGN KEY (tenant_id, folder_id) REFERENCES folders (tenant_id, id),
    CONSTRAINT documents_title_valid CHECK (length(title) BETWEEN 1 AND 200 AND title = btrim(title)),
    -- Mirrors com.docflow.documents.DocumentStatus (IN_REVIEW and PUBLISHED come with the workflow engine).
    CONSTRAINT documents_status_valid CHECK (status IN ('DRAFT', 'IN_REVIEW', 'PUBLISHED', 'ARCHIVED'))
);
CREATE INDEX documents_folder_idx ON documents (tenant_id, folder_id);

-- An upload in flight: the API has handed out a signed URL for one exact file (name, type, size,
-- SHA-256), and the file becomes a version only after the API has checked what arrived.
-- Mirrors com.docflow.documents.UploadStatus:
--   PENDING -> VERIFYING -> COMPLETED | REJECTED,  PENDING/VERIFYING -> EXPIRED (cleanup job)
CREATE TABLE uploads (
    id               UUID        PRIMARY KEY,
    tenant_id        TEXT        NOT NULL REFERENCES tenants (id),
    folder_id        BIGINT      NOT NULL,
    document_id      BIGINT,      -- NULL: the upload creates a new document
    based_on_version INT,         -- a new version: the version number the uploader was looking at
    title            TEXT,        -- a new document: its title
    file_name        TEXT        NOT NULL,
    mime_type        TEXT        NOT NULL,
    size_bytes       BIGINT      NOT NULL,
    sha256           TEXT        NOT NULL,
    comment          TEXT,
    staging_key      TEXT,        -- where the browser uploads to; NULL when the content was already stored
    status           TEXT        NOT NULL,
    failure_code     TEXT,        -- why it was rejected, e.g. checksum_mismatch, stale_version
    created_by       TEXT        NOT NULL,
    created_at       TIMESTAMPTZ NOT NULL,
    expires_at       TIMESTAMPTZ NOT NULL,
    finished_at      TIMESTAMPTZ,
    version          BIGINT      NOT NULL DEFAULT 0,
    CONSTRAINT uploads_tenant_id_uq UNIQUE (tenant_id, id),
    CONSTRAINT uploads_folder_fk FOREIGN KEY (tenant_id, folder_id) REFERENCES folders (tenant_id, id),
    CONSTRAINT uploads_document_fk FOREIGN KEY (tenant_id, document_id) REFERENCES documents (tenant_id, id),
    CONSTRAINT uploads_status_valid CHECK (status IN ('PENDING', 'VERIFYING', 'COMPLETED', 'REJECTED', 'EXPIRED')),
    CONSTRAINT uploads_target_shape CHECK (
        (document_id IS NULL AND based_on_version IS NULL AND title IS NOT NULL)
        OR (document_id IS NOT NULL AND based_on_version IS NOT NULL AND title IS NULL)),
    CONSTRAINT uploads_finished_shape CHECK ((status IN ('COMPLETED', 'REJECTED', 'EXPIRED')) = (finished_at IS NOT NULL)),
    CONSTRAINT uploads_failure_shape CHECK ((status = 'REJECTED') = (failure_code IS NOT NULL)),
    CONSTRAINT uploads_staging_key_shape CHECK (staging_key IS NULL OR staging_key = tenant_id || '/staging/' || id::text),
    CONSTRAINT uploads_sha256_format CHECK (sha256 ~ '^[0-9a-f]{64}$'),
    CONSTRAINT uploads_size_valid CHECK (size_bytes > 0),
    CONSTRAINT uploads_file_name_valid CHECK (length(file_name) BETWEEN 1 AND 255),
    CONSTRAINT uploads_title_valid CHECK (title IS NULL OR (length(title) BETWEEN 1 AND 200 AND title = btrim(title))),
    CONSTRAINT uploads_comment_valid CHECK (comment IS NULL OR length(comment) <= 1000)
);
-- The cleanup job looks for unfinished uploads past their expiry.
CREATE INDEX uploads_unfinished_idx ON uploads (tenant_id, expires_at) WHERE status IN ('PENDING', 'VERIFYING');

-- Immutable. Each version points at a blob by hash; the composite foreign keys make sure it is the
-- same tenant's document and blob, and that the size recorded here is the blob's size.
CREATE TABLE document_versions (
    id          BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id   TEXT        NOT NULL REFERENCES tenants (id),
    document_id BIGINT      NOT NULL,
    number      INT         NOT NULL,  -- 1, 2, 3, ... per document, no gaps (trigger below)
    blob_sha256 TEXT        NOT NULL,
    size_bytes  BIGINT      NOT NULL,
    mime_type   TEXT        NOT NULL,
    file_name   TEXT        NOT NULL,
    comment     TEXT,
    upload_id   UUID        NOT NULL,  -- the upload it came from: one upload, at most one version
    created_by  TEXT        NOT NULL,
    created_at  TIMESTAMPTZ NOT NULL,
    CONSTRAINT document_versions_tenant_document_id_uq UNIQUE (tenant_id, document_id, id),
    CONSTRAINT document_versions_number_uq UNIQUE (document_id, number),
    CONSTRAINT document_versions_upload_uq UNIQUE (upload_id),
    CONSTRAINT document_versions_document_fk FOREIGN KEY (tenant_id, document_id) REFERENCES documents (tenant_id, id),
    CONSTRAINT document_versions_blob_fk FOREIGN KEY (tenant_id, blob_sha256, size_bytes)
        REFERENCES blobs (tenant_id, sha256, size_bytes),
    CONSTRAINT document_versions_upload_fk FOREIGN KEY (tenant_id, upload_id) REFERENCES uploads (tenant_id, id),
    CONSTRAINT document_versions_number_valid CHECK (number >= 1),
    CONSTRAINT document_versions_file_name_valid CHECK (length(file_name) BETWEEN 1 AND 255),
    CONSTRAINT document_versions_comment_valid CHECK (comment IS NULL OR length(comment) <= 1000)
);

-- A document's current version must be one of ITS versions.
ALTER TABLE documents ADD CONSTRAINT documents_current_version_fk
    FOREIGN KEY (tenant_id, id, current_version_id) REFERENCES document_versions (tenant_id, document_id, id);

-- ---- audit trail ---------------------------------------------------------------------------------

-- Who did what, when: every change, every download and every rejected upload. Written in the same
-- transaction as the change itself (a change without its audit record can't commit).
CREATE TABLE audit_events (
    id          BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id   TEXT        NOT NULL REFERENCES tenants (id),
    occurred_at TIMESTAMPTZ NOT NULL,
    actor       TEXT        NOT NULL,
    action      TEXT        NOT NULL,
    entity_type TEXT        NOT NULL,
    entity_id   TEXT        NOT NULL,
    document_id BIGINT,                -- set for anything about a document: its history in one query
    details     JSONB       NOT NULL DEFAULT '{}'::jsonb,
    CONSTRAINT audit_events_entity_type_valid CHECK (entity_type IN ('FOLDER', 'DOCUMENT', 'UPLOAD')),
    CONSTRAINT audit_events_action_valid CHECK (action ~ '^[A-Z][A-Z_]{2,49}$'),
    CONSTRAINT audit_events_details_object CHECK (jsonb_typeof(details) = 'object')
);
CREATE INDEX audit_events_recent_idx ON audit_events (tenant_id, id DESC);
CREATE INDEX audit_events_document_idx ON audit_events (tenant_id, document_id, id DESC) WHERE document_id IS NOT NULL;

-- ---- database-enforced rules -----------------------------------------------------------------------

-- Append-only tables: refuse UPDATE, DELETE and TRUNCATE whoever asks (even the schema owner).
-- Retention (milestone 4) will add a narrow, audited way to delete expired versions.
CREATE FUNCTION forbid_change() RETURNS trigger
    LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION '% is append-only: % refused', TG_TABLE_NAME, TG_OP USING ERRCODE = 'DF000';
END
$$;

CREATE TRIGGER document_versions_append_only BEFORE UPDATE OR DELETE ON document_versions
    FOR EACH ROW EXECUTE FUNCTION forbid_change();
CREATE TRIGGER document_versions_no_truncate BEFORE TRUNCATE ON document_versions
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_change();
CREATE TRIGGER blobs_append_only BEFORE UPDATE OR DELETE ON blobs
    FOR EACH ROW EXECUTE FUNCTION forbid_change();
CREATE TRIGGER blobs_no_truncate BEFORE TRUNCATE ON blobs
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_change();
CREATE TRIGGER audit_events_append_only BEFORE UPDATE OR DELETE ON audit_events
    FOR EACH ROW EXECUTE FUNCTION forbid_change();
CREATE TRIGGER audit_events_no_truncate BEFORE TRUNCATE ON audit_events
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_change();

-- Version numbers are consecutive per document: the next one is always max + 1. Together with the
-- unique (document_id, number), two concurrent uploads can't both become "version 3" and none can
-- skip a number. (The API also locks the document row first, so a race ends in a clean 409.)
-- SECURITY DEFINER: counts every version of the document, whatever the caller may see.
CREATE FUNCTION check_version_number() RETURNS trigger
    LANGUAGE plpgsql SECURITY DEFINER SET search_path FROM CURRENT AS $$
DECLARE
    expected INT;
BEGIN
    SELECT COALESCE(MAX(number), 0) + 1 INTO expected FROM document_versions WHERE document_id = NEW.document_id;
    IF NEW.number <> expected THEN
        RAISE EXCEPTION 'document % would get version %, but the next version is %', NEW.document_id, NEW.number, expected
            USING ERRCODE = 'DF002';
    END IF;
    RETURN NEW;
END
$$;
CREATE TRIGGER document_versions_number_sequence BEFORE INSERT ON document_versions
    FOR EACH ROW EXECUTE FUNCTION check_version_number();

-- Checked at COMMIT (deferred): no transaction may leave a document without a current version.
-- It re-reads the row, because the document is inserted first and gets its version a moment later.
CREATE FUNCTION check_document_has_version() RETURNS trigger
    LANGUAGE plpgsql SECURITY DEFINER SET search_path FROM CURRENT AS $$
BEGIN
    IF EXISTS (SELECT 1 FROM documents WHERE id = NEW.id AND current_version_id IS NULL) THEN
        RAISE EXCEPTION 'document % has no current version', NEW.id USING ERRCODE = 'DF001';
    END IF;
    RETURN NULL;
END
$$;
CREATE CONSTRAINT TRIGGER documents_have_a_version AFTER INSERT OR UPDATE ON documents
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION check_document_has_version();

-- ---- row-level security --------------------------------------------------------------------------

-- current_setting(..., true) is NULL when no tenant was set, and "tenant_id = NULL" matches no row.
ALTER TABLE folders ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON folders
    USING (tenant_id = current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id = current_setting('app.tenant_id', true));

ALTER TABLE folder_acl ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON folder_acl
    USING (tenant_id = current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id = current_setting('app.tenant_id', true));

ALTER TABLE blobs ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON blobs
    USING (tenant_id = current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id = current_setting('app.tenant_id', true));

ALTER TABLE documents ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON documents
    USING (tenant_id = current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id = current_setting('app.tenant_id', true));

ALTER TABLE uploads ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON uploads
    USING (tenant_id = current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id = current_setting('app.tenant_id', true));

ALTER TABLE document_versions ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON document_versions
    USING (tenant_id = current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id = current_setting('app.tenant_id', true));

ALTER TABLE audit_events ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON audit_events
    USING (tenant_id = current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id = current_setting('app.tenant_id', true));

-- ---- privileges for the app's login ----------------------------------------------------------------

-- In Docker Compose the init script already grants this; in tests Flyway creates the schema itself.
GRANT USAGE ON SCHEMA ${flyway:defaultSchema} TO ${appRole};
GRANT SELECT ON tenants TO ${appRole};
GRANT SELECT, INSERT ON folders TO ${appRole};
GRANT UPDATE (name, inherit_acl, updated_by, updated_at, version) ON folders TO ${appRole};
GRANT SELECT, INSERT, DELETE ON folder_acl TO ${appRole};  -- an access list is replaced as a whole
GRANT SELECT, INSERT ON blobs TO ${appRole};
GRANT SELECT, INSERT ON documents TO ${appRole};
GRANT UPDATE (title, status, current_version_id, updated_by, updated_at, version) ON documents TO ${appRole};
GRANT SELECT, INSERT ON uploads TO ${appRole};
GRANT UPDATE (status, failure_code, finished_at, version) ON uploads TO ${appRole};
GRANT SELECT, INSERT ON document_versions TO ${appRole};
GRANT SELECT, INSERT ON audit_events TO ${appRole};
