-- Milestone 5: virus scanning (ClamAV).
--
-- Every new upload is scanned before it becomes a version (UploadService): a file ClamAV flags is
-- refused, and if ClamAV can't be reached nothing is accepted (fail closed). The result is kept
-- per stored file, like blobs: identical content is scanned once.
--
-- Files stored before this migration were never scanned: they start PENDING and a background job
-- scans each once. One found INFECTED is quarantined: it can't be downloaded or submitted for review.
--
-- Text extraction (search) only reads files ClamAV has passed (BlobTexts.claimNext): Tika is a big
-- parser, and malware is made to break parsers. A quarantined file's text is dropped (trigger below).

CREATE TABLE blob_scans (
    tenant_id  TEXT        NOT NULL,
    sha256     TEXT        NOT NULL,
    status     TEXT        NOT NULL,            -- PENDING, CLEAN, INFECTED (mirrors com.docflow.documents.scanning.ScanStatus)
    signature  TEXT,                            -- what ClamAV found, e.g. Win.Test.EICAR_HDB-1 (INFECTED only)
    engine     TEXT,                            -- the ClamAV and database version that scanned it
    scanned_at TIMESTAMPTZ,
    attempts   INT         NOT NULL DEFAULT 0,  -- background scans that couldn't reach ClamAV
    not_before TIMESTAMPTZ,                     -- NULL: due now; otherwise claimed, or waiting to retry
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant_id, sha256),
    CONSTRAINT blob_scans_blob_fk FOREIGN KEY (tenant_id, sha256) REFERENCES blobs (tenant_id, sha256),
    CONSTRAINT blob_scans_status_valid CHECK (status IN ('PENDING', 'CLEAN', 'INFECTED')),
    CONSTRAINT blob_scans_signature_iff_infected CHECK ((status = 'INFECTED') = (signature IS NOT NULL)),
    CONSTRAINT blob_scans_scanned_iff_done CHECK ((status = 'PENDING') = (scanned_at IS NULL))
);
CREATE INDEX blob_scans_pending_idx ON blob_scans (tenant_id, created_at) WHERE status = 'PENDING';

-- Everything stored so far: scan it in the background.
INSERT INTO blob_scans (tenant_id, sha256, status, created_at)
SELECT tenant_id, sha256, 'PENDING', created_at FROM blobs;

-- A quarantined file's text goes, like a purged file's (V7): search no longer finds a document by
-- it, and the status change queues the documents using the file for re-indexing.
CREATE FUNCTION forget_text_of_infected_blob() RETURNS trigger
    LANGUAGE plpgsql AS $$
BEGIN
    UPDATE blob_texts SET status = 'FAILED', content = NULL, characters = NULL, truncated = false, failure = 'quarantined',
                          not_before = NULL, finished_at = NEW.scanned_at
    WHERE tenant_id = NEW.tenant_id AND sha256 = NEW.sha256 AND status <> 'PURGED';
    RETURN NULL;
END
$$;
CREATE TRIGGER blob_scans_text AFTER INSERT OR UPDATE OF status ON blob_scans
    FOR EACH ROW WHEN (NEW.status = 'INFECTED') EXECUTE FUNCTION forget_text_of_infected_blob();

ALTER TABLE blob_scans ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON blob_scans
    USING (tenant_id = current_setting('app.tenant_id', true))
    WITH CHECK (tenant_id = current_setting('app.tenant_id', true));

GRANT SELECT, INSERT ON blob_scans TO ${appRole};
GRANT UPDATE (status, signature, engine, scanned_at, attempts, not_before) ON blob_scans TO ${appRole};
