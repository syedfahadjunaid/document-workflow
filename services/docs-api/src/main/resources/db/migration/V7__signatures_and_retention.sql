-- Milestone 4: signed decisions, retention policies and legal holds.
--
--   signatures          every approve/reject decision, signed with the server's key (Ed25519) and
--                       chained per tenant: each entry includes the hash of the one before it, so
--                       changing, removing or inserting an entry anywhere breaks the chain.
--   retention_policies  per folder (inherited by subfolders): how long a replaced version is kept.
--   legal_holds         on a folder (and everything below it) or a document: retention deletes nothing
--                       it covers until the hold is released.
--   version_purges      a version whose file retention deleted. The version row itself stays (number,
--                       hash, who uploaded it), as do its signatures and its audit trail.
--   blob_purges         stored content whose bytes were deleted from object storage, because no
--                       remaining version uses them any more.

-- ---- signatures ------------------------------------------------------------------------------------

CREATE TABLE signatures (
    tenant_id      TEXT        NOT NULL REFERENCES tenants (id),
    seq            BIGINT      NOT NULL,  -- 1, 2, 3, ... per tenant, no gaps (trigger below)
    document_id    BIGINT      NOT NULL,
    version_number INT         NOT NULL,
    version_sha256 TEXT        NOT NULL,  -- the exact file that was approved or rejected
    review_id      BIGINT      NOT NULL,
    task_id        BIGINT      NOT NULL,
    step           INT         NOT NULL,
    decision       TEXT        NOT NULL,
    signer         TEXT        NOT NULL,
    signed_at      TIMESTAMPTZ NOT NULL,
    comment_sha256 TEXT,                  -- the decision's comment, by hash (the text is in the task and audit trail)
    previous_hash  TEXT        NOT NULL,  -- the hash of entry seq - 1 (64 zeros for the first)
    hash           TEXT        NOT NULL,  -- SHA-256 of this entry's canonical form, previous_hash included
    key_id         TEXT        NOT NULL,  -- which server key signed it (an alias in the API's keystore)
    signature      TEXT        NOT NULL,  -- Ed25519 over the canonical form, base64
    PRIMARY KEY (tenant_id, seq),
    CONSTRAINT signatures_task_uq UNIQUE (tenant_id, task_id),
    CONSTRAINT signatures_document_fk FOREIGN KEY (tenant_id, document_id) REFERENCES documents (tenant_id, id),
    CONSTRAINT signatures_task_fk FOREIGN KEY (tenant_id, review_id, task_id) REFERENCES step_tasks (tenant_id, instance_id, id),
    CONSTRAINT signatures_seq_valid CHECK (seq >= 1),
    CONSTRAINT signatures_decision_valid CHECK (decision IN ('APPROVED', 'REJECTED')),
    CONSTRAINT signatures_hash_format CHECK (version_sha256 ~ '^[0-9a-f]{64}$' AND previous_hash ~ '^[0-9a-f]{64}$'
        AND hash ~ '^[0-9a-f]{64}$' AND (comment_sha256 IS NULL OR comment_sha256 ~ '^[0-9a-f]{64}$'))
);
CREATE INDEX signatures_review_idx ON signatures (tenant_id, review_id, seq);

CREATE TRIGGER signatures_append_only BEFORE UPDATE OR DELETE ON signatures
    FOR EACH ROW EXECUTE FUNCTION forbid_change();
CREATE TRIGGER signatures_no_truncate BEFORE TRUNCATE ON signatures
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_change();

-- A new entry must continue the chain: the next number, and the previous entry's hash. The API
-- already appends one at a time (an advisory lock per tenant); this catches a bug, or a hand-made
-- INSERT. (The real proof is the verify endpoint: it recomputes every hash and checks every signature.)
-- SECURITY DEFINER: reads the chain's last entry whatever the caller may see.
CREATE FUNCTION check_signature_chain() RETURNS trigger
    LANGUAGE plpgsql SECURITY DEFINER SET search_path FROM CURRENT AS $$
DECLARE
    last_seq  BIGINT;
    last_hash TEXT;
BEGIN
    SELECT seq, hash INTO last_seq, last_hash FROM signatures WHERE tenant_id = NEW.tenant_id ORDER BY seq DESC LIMIT 1;
    IF NEW.seq <> COALESCE(last_seq, 0) + 1 OR NEW.previous_hash <> COALESCE(last_hash, repeat('0', 64)) THEN
        RAISE EXCEPTION 'signature % of tenant % does not continue the chain (last entry: %)', NEW.seq, NEW.tenant_id, last_seq
            USING ERRCODE = 'DF005';
    END IF;
    RETURN NEW;
END
$$;
CREATE TRIGGER signatures_continue_the_chain BEFORE INSERT ON signatures
    FOR EACH ROW EXECUTE FUNCTION check_signature_chain();

-- ---- retention policies and legal holds ---------------------------------------------------------------

CREATE TABLE retention_policies (
    tenant_id          TEXT        NOT NULL REFERENCES tenants (id),
    folder_id          BIGINT      NOT NULL,
    keep_replaced_days INT         NOT NULL,  -- a replaced version's file is deleted this many days after it was replaced
    updated_by         TEXT        NOT NULL,
    updated_at         TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (tenant_id, folder_id),
    CONSTRAINT retention_policies_folder_fk FOREIGN KEY (tenant_id, folder_id) REFERENCES folders (tenant_id, id),
    CONSTRAINT retention_policies_days_valid CHECK (keep_replaced_days BETWEEN 0 AND 36500)
);

CREATE TABLE legal_holds (
    id             BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id      TEXT        NOT NULL REFERENCES tenants (id),
    folder_id      BIGINT,                -- a hold on a folder covers its subfolders and their documents
    document_id    BIGINT,
    reason         TEXT        NOT NULL,
    placed_by      TEXT        NOT NULL,
    placed_at      TIMESTAMPTZ NOT NULL,
    released_by    TEXT,
    released_at    TIMESTAMPTZ,
    release_reason TEXT,
    CONSTRAINT legal_holds_tenant_id_uq UNIQUE (tenant_id, id),
    CONSTRAINT legal_holds_folder_fk FOREIGN KEY (tenant_id, folder_id) REFERENCES folders (tenant_id, id),
    CONSTRAINT legal_holds_document_fk FOREIGN KEY (tenant_id, document_id) REFERENCES documents (tenant_id, id),
    CONSTRAINT legal_holds_one_target CHECK ((folder_id IS NULL) <> (document_id IS NULL)),
    CONSTRAINT legal_holds_reason_valid CHECK (length(reason) BETWEEN 1 AND 500 AND reason = btrim(reason)),
    CONSTRAINT legal_holds_release_complete CHECK ((released_at IS NULL) = (released_by IS NULL)
        AND (released_at IS NULL) = (release_reason IS NULL)),
    CONSTRAINT legal_holds_release_reason_valid CHECK (release_reason IS NULL
        OR (length(release_reason) BETWEEN 1 AND 500 AND release_reason = btrim(release_reason)))
);
CREATE INDEX legal_holds_active_idx ON legal_holds (tenant_id, folder_id, document_id) WHERE released_at IS NULL;

-- A hold is released once and is history after that; holds are never deleted.
CREATE FUNCTION check_hold_released_once() RETURNS trigger
    LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'legal holds are history: DELETE refused' USING ERRCODE = 'DF000';
    END IF;
    IF OLD.released_at IS NOT NULL THEN
        RAISE EXCEPTION 'legal hold % was released already', OLD.id USING ERRCODE = 'DF006';
    END IF;
    RETURN NEW;
END
$$;
CREATE TRIGGER legal_holds_released_once BEFORE UPDATE OR DELETE ON legal_holds
    FOR EACH ROW EXECUTE FUNCTION check_hold_released_once();

-- ---- what retention deleted ------------------------------------------------------------------------

CREATE TABLE version_purges (
    tenant_id   TEXT        NOT NULL,
    version_id  BIGINT      NOT NULL,
    document_id BIGINT      NOT NULL,
    purged_at   TIMESTAMPTZ NOT NULL,
    reason      TEXT        NOT NULL,  -- which policy, how many days: for people reading the history
    PRIMARY KEY (tenant_id, version_id),
    CONSTRAINT version_purges_version_fk FOREIGN KEY (tenant_id, document_id, version_id)
        REFERENCES document_versions (tenant_id, document_id, id)
);
CREATE TRIGGER version_purges_append_only BEFORE UPDATE OR DELETE ON version_purges
    FOR EACH ROW EXECUTE FUNCTION forbid_change();
CREATE TRIGGER version_purges_no_truncate BEFORE TRUNCATE ON version_purges
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_change();

-- A row: this content's bytes are deleted (object_deleted_at set) or about to be. If the same file is
-- uploaded again later, the upload stores it anew and removes the row.
CREATE TABLE blob_purges (
    tenant_id         TEXT        NOT NULL,
    sha256            TEXT        NOT NULL,
    purged_at         TIMESTAMPTZ NOT NULL,
    object_deleted_at TIMESTAMPTZ,
    PRIMARY KEY (tenant_id, sha256),
    CONSTRAINT blob_purges_blob_fk FOREIGN KEY (tenant_id, sha256) REFERENCES blobs (tenant_id, sha256)
);

-- The extracted text goes with the file (and comes back, to be read again, if the file does).
ALTER TABLE blob_texts DROP CONSTRAINT blob_texts_status_valid;
ALTER TABLE blob_texts ADD CONSTRAINT blob_texts_status_valid
    CHECK (status IN ('PENDING', 'DONE', 'EMPTY', 'FAILED', 'PURGED'));

CREATE FUNCTION forget_text_of_purged_blob() RETURNS trigger
    LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        UPDATE blob_texts SET status = 'PURGED', content = NULL, characters = NULL, truncated = false, failure = NULL,
                              not_before = NULL, finished_at = NEW.purged_at
        WHERE tenant_id = NEW.tenant_id AND sha256 = NEW.sha256;
        RETURN NULL;
    END IF;
    UPDATE blob_texts SET status = 'PENDING', content = NULL, characters = NULL, truncated = false, failure = NULL,
                          attempts = 0, not_before = NULL, finished_at = NULL
    WHERE tenant_id = OLD.tenant_id AND sha256 = OLD.sha256;
    RETURN NULL;
END
$$;
CREATE TRIGGER blob_purges_text AFTER INSERT OR DELETE ON blob_purges
    FOR EACH ROW EXECUTE FUNCTION forget_text_of_purged_blob();

-- ---- row-level security and privileges -------------------------------------------------------------

ALTER TABLE signatures ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON signatures
    USING (tenant_id = current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id = current_setting('app.tenant_id', true));

ALTER TABLE retention_policies ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON retention_policies
    USING (tenant_id = current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id = current_setting('app.tenant_id', true));

ALTER TABLE legal_holds ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON legal_holds
    USING (tenant_id = current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id = current_setting('app.tenant_id', true));

ALTER TABLE version_purges ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON version_purges
    USING (tenant_id = current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id = current_setting('app.tenant_id', true));

ALTER TABLE blob_purges ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON blob_purges
    USING (tenant_id = current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id = current_setting('app.tenant_id', true));

GRANT SELECT, INSERT ON signatures TO ${appRole};
GRANT SELECT, INSERT, UPDATE, DELETE ON retention_policies TO ${appRole};  -- a policy is set, changed or removed (audited)
GRANT SELECT, INSERT ON legal_holds TO ${appRole};
GRANT UPDATE (released_by, released_at, release_reason) ON legal_holds TO ${appRole};
GRANT SELECT, INSERT ON version_purges TO ${appRole};
GRANT SELECT, INSERT, DELETE ON blob_purges TO ${appRole};
GRANT UPDATE (object_deleted_at) ON blob_purges TO ${appRole};
