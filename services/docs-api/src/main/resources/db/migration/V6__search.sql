-- Milestone 3: full-text search.
--
--   blob_texts    the text Apache Tika extracted from each stored file. Keyed like blobs (tenant +
--                 SHA-256), so identical files are read once. Kept in Postgres, so the search index
--                 can be rebuilt at any time without extracting everything again.
--   search_queue  the search index's outbox: one row per document whose latest state isn't in
--                 OpenSearch yet. Triggers add rows in the same transaction as the change itself, so
--                 no change can be committed without also being queued. The indexer sends the
--                 document's CURRENT state to OpenSearch, then removes the row.
--
-- The index itself holds no permissions: folder access is checked inside every search query, so
-- an access-list change needs no re-indexing.

-- ---- extracted text ------------------------------------------------------------------------------

-- Mirrors com.docflow.search.TextStatus:
--   PENDING  waiting for (or being read by) the extraction worker
--   DONE     text found (content holds it, at most docflow.search.max-text-chars characters)
--   EMPTY    the file has no text Tika can read (an image, a scan: there is no OCR)
--   FAILED   unreadable (a broken or encrypted file) or too many failed attempts (failure says which)
CREATE TABLE blob_texts (
    tenant_id   TEXT        NOT NULL,
    sha256      TEXT        NOT NULL,
    status      TEXT        NOT NULL DEFAULT 'PENDING',
    content     TEXT,
    characters  INT,
    truncated   BOOLEAN     NOT NULL DEFAULT false,
    failure     TEXT,
    attempts    INT         NOT NULL DEFAULT 0,
    not_before  TIMESTAMPTZ,            -- NULL: due now; otherwise claimed by a worker, or waiting to retry
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    finished_at TIMESTAMPTZ,
    PRIMARY KEY (tenant_id, sha256),
    CONSTRAINT blob_texts_blob_fk FOREIGN KEY (tenant_id, sha256) REFERENCES blobs (tenant_id, sha256),
    CONSTRAINT blob_texts_status_valid CHECK (status IN ('PENDING', 'DONE', 'EMPTY', 'FAILED')),
    CONSTRAINT blob_texts_content_iff_done CHECK ((status = 'DONE') = (content IS NOT NULL)),
    CONSTRAINT blob_texts_failure_iff_failed CHECK ((status = 'FAILED') = (failure IS NOT NULL)),
    CONSTRAINT blob_texts_characters_valid CHECK (characters IS NULL OR characters >= 0)
);
CREATE INDEX blob_texts_pending_idx ON blob_texts (tenant_id, created_at) WHERE status = 'PENDING';

-- Every stored file gets its text extracted: a new blob row queues it.
CREATE FUNCTION queue_text_extraction() RETURNS trigger
    LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO blob_texts (tenant_id, sha256) VALUES (NEW.tenant_id, NEW.sha256);
    RETURN NULL;
END
$$;

-- ---- the search index's outbox -------------------------------------------------------------------

-- A newer change always gets a higher number. The indexer remembers the number it saw when it
-- claimed a row, and removes the row only if the number is unchanged: a change made while it was
-- busy keeps the document queued, so the newer state is indexed too.
CREATE SEQUENCE search_queue_changes;

CREATE TABLE search_queue (
    tenant_id   TEXT   NOT NULL,
    document_id BIGINT NOT NULL,
    change      BIGINT NOT NULL,
    not_before  TIMESTAMPTZ,                -- NULL: due now; otherwise claimed by the indexer, or waiting to retry
    attempts    INT    NOT NULL DEFAULT 0,  -- failed attempts since the last success
    last_error  TEXT,
    PRIMARY KEY (tenant_id, document_id),
    CONSTRAINT search_queue_document_fk FOREIGN KEY (tenant_id, document_id) REFERENCES documents (tenant_id, id)
);
CREATE INDEX search_queue_due_idx ON search_queue (tenant_id, change);

-- Any insert or update of a document (title, status, a new current version, ...) queues it.
CREATE FUNCTION queue_document_for_search() RETURNS trigger
    LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO search_queue (tenant_id, document_id, change)
    VALUES (NEW.tenant_id, NEW.id, nextval('search_queue_changes'))
    ON CONFLICT (tenant_id, document_id) DO UPDATE SET change = EXCLUDED.change;
    RETURN NULL;
END
$$;

-- A file's text is ready (or known to be missing): queue every document whose CURRENT version is
-- that file. Its index entry then gets the text.
CREATE FUNCTION queue_documents_of_blob() RETURNS trigger
    LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO search_queue (tenant_id, document_id, change)
    SELECT d.tenant_id, d.id, nextval('search_queue_changes')
    FROM documents d
    JOIN document_versions v ON v.tenant_id = d.tenant_id AND v.id = d.current_version_id
    WHERE d.tenant_id = NEW.tenant_id AND v.blob_sha256 = NEW.sha256
    ORDER BY d.id   -- rows are locked in id order, like the indexer does: no deadlock between the two
    ON CONFLICT (tenant_id, document_id) DO UPDATE SET change = EXCLUDED.change;
    RETURN NULL;
END
$$;

-- For queue_documents_of_blob: which versions are this file?
CREATE INDEX document_versions_blob_idx ON document_versions (tenant_id, blob_sha256);

-- ---- what exists already (documents uploaded before this migration) -------------------------------

INSERT INTO blob_texts (tenant_id, sha256, created_at) SELECT tenant_id, sha256, created_at FROM blobs;
INSERT INTO search_queue (tenant_id, document_id, change)
SELECT tenant_id, id, nextval('search_queue_changes') FROM documents ORDER BY id;

-- ---- triggers (after the backfill, so it doesn't queue things twice) -------------------------------

CREATE TRIGGER blobs_queue_text_extraction AFTER INSERT ON blobs
    FOR EACH ROW EXECUTE FUNCTION queue_text_extraction();
CREATE TRIGGER documents_queue_for_search AFTER INSERT OR UPDATE ON documents
    FOR EACH ROW EXECUTE FUNCTION queue_document_for_search();
CREATE TRIGGER blob_texts_queue_documents AFTER UPDATE OF status ON blob_texts
    FOR EACH ROW WHEN (OLD.status IS DISTINCT FROM NEW.status) EXECUTE FUNCTION queue_documents_of_blob();

-- ---- audit: rebuilding a tenant's search index is recorded ----------------------------------------

ALTER TABLE audit_events DROP CONSTRAINT audit_events_entity_type_valid;
ALTER TABLE audit_events ADD CONSTRAINT audit_events_entity_type_valid
    CHECK (entity_type IN ('FOLDER', 'DOCUMENT', 'UPLOAD', 'REVIEW', 'WORKFLOW', 'SEARCH_INDEX'));

-- ---- row-level security and privileges -------------------------------------------------------------

ALTER TABLE blob_texts ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON blob_texts
    USING (tenant_id = current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id = current_setting('app.tenant_id', true));

ALTER TABLE search_queue ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON search_queue
    USING (tenant_id = current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id = current_setting('app.tenant_id', true));

-- The triggers run as the app's login (they're not SECURITY DEFINER), hence INSERT and the sequence.
GRANT SELECT, INSERT ON blob_texts TO ${appRole};
GRANT UPDATE (status, content, characters, truncated, failure, attempts, not_before, finished_at) ON blob_texts TO ${appRole};
GRANT SELECT, INSERT, DELETE ON search_queue TO ${appRole};
GRANT UPDATE (change, not_before, attempts, last_error) ON search_queue TO ${appRole};
GRANT USAGE ON SEQUENCE search_queue_changes TO ${appRole};
