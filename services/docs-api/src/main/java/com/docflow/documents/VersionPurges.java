package com.docflow.documents;

import com.docflow.audit.AuditEntity;
import com.docflow.audit.AuditTrail;
import com.docflow.shared.Actor;
import com.docflow.storage.BlobStorage;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Deleting the files of replaced versions, for the retention module (which decides what and when).
 *
 * <p>"Files go, records stay": a deleted version keeps its row (number, file name, SHA-256, who
 * uploaded it), its signatures and its audit trail; a {@code version_purges} row says its file is
 * gone. Nothing append-only is ever deleted. The bytes are deleted only when no remaining version
 * uses them (identical files are stored once, see {@code blobs}): then a {@code blob_purges} row
 * is written, and {@link #deleteNextPurgedFile} removes the object from storage afterwards, outside
 * the transaction that decided it.
 *
 * <p>Races with uploads of the same content are handled with a lock per stored file
 * ({@link Blobs#lock}): an upload reusing a file and the decision to delete it can't interleave.
 * An upload of content whose bytes were deleted stores it anew (see {@code UploadService}).
 */
@Service
public class VersionPurges {

    /**
     * @param deleted     the version's file was marked deleted now (false: it was already)
     * @param fileRemoved its bytes go too (false: another version still uses the same file)
     */
    public record Outcome(boolean deleted, boolean fileRemoved) {}

    private final JdbcClient jdbc;
    private final Blobs blobs;
    private final BlobStorage storage;
    private final AuditTrail audit;
    private final Clock clock;

    VersionPurges(JdbcClient jdbc, Blobs blobs, BlobStorage storage, AuditTrail audit, Clock clock) {
        this.jdbc = jdbc;
        this.blobs = blobs;
        this.storage = storage;
        this.audit = audit;
        this.clock = clock;
    }

    /**
     * Deletes one replaced version's file. Never the current or the published version. Runs in the
     * caller's transaction (the retention module's, which has just re-checked holds and policy).
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Outcome purge(Actor actor, long documentId, long versionId, String reason) {
        String tenant = actor.tenantId();
        record Version(int number, String fileName, String sha256, boolean current, boolean published) {}
        Version version = jdbc.sql("""
                SELECT v.number, v.file_name, v.blob_sha256, v.id = d.current_version_id AS current,
                       v.id IS NOT DISTINCT FROM d.published_version_id AS published
                FROM document_versions v
                JOIN documents d ON d.tenant_id = v.tenant_id AND d.id = v.document_id
                WHERE v.tenant_id = :tenant AND v.document_id = :document AND v.id = :version
                """)
                .param("tenant", tenant).param("document", documentId).param("version", versionId)
                .query((rs, row) -> new Version(rs.getInt("number"), rs.getString("file_name"), rs.getString("blob_sha256"),
                        rs.getBoolean("current"), rs.getBoolean("published")))
                .single();
        if (version.current() || version.published()) {
            throw new IllegalStateException("Version " + versionId + " is the current or published one: never deleted");
        }
        Instant now = clock.instant();
        blobs.lock(tenant, version.sha256());
        int inserted = jdbc.sql("""
                INSERT INTO version_purges (tenant_id, version_id, document_id, purged_at, reason)
                VALUES (:tenant, :version, :document, :at, :reason)
                ON CONFLICT (tenant_id, version_id) DO NOTHING
                """)
                .param("tenant", tenant).param("version", versionId).param("document", documentId)
                .param("at", utc(now)).param("reason", reason)
                .update();
        if (inserted == 0) {
            return new Outcome(false, false); // deleted already (another instance was quicker)
        }
        boolean unused = jdbc.sql("""
                SELECT NOT EXISTS (
                    SELECT 1 FROM document_versions v
                    WHERE v.tenant_id = :tenant AND v.blob_sha256 = :sha256
                      AND NOT EXISTS (SELECT 1 FROM version_purges p WHERE p.tenant_id = v.tenant_id AND p.version_id = v.id))
                """)
                .param("tenant", tenant).param("sha256", version.sha256())
                .query(Boolean.class).single();
        if (unused) {
            jdbc.sql("""
                    INSERT INTO blob_purges (tenant_id, sha256, purged_at) VALUES (:tenant, :sha256, :at)
                    ON CONFLICT (tenant_id, sha256) DO NOTHING
                    """)
                    .param("tenant", tenant).param("sha256", version.sha256()).param("at", utc(now))
                    .update();
        }
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("number", version.number());
        details.put("fileName", version.fileName());
        details.put("sha256", version.sha256());
        details.put("reason", reason);
        details.put("fileRemoved", unused);
        audit.record(actor, "VERSION_FILE_DELETED", AuditEntity.DOCUMENT, documentId, documentId, details);
        return new Outcome(true, unused);
    }

    /**
     * Removes the bytes of one deleted file from object storage (its own transaction); false if none
     * is waiting. The row stays locked during the (quick) storage call, so an upload of the same
     * content, which removes the row to store the file again, waits for it rather than racing it.
     */
    @Transactional
    public boolean deleteNextPurgedFile(String tenantId) {
        Optional<String> sha256 = jdbc.sql("""
                SELECT sha256 FROM blob_purges
                WHERE tenant_id = :tenant AND object_deleted_at IS NULL
                ORDER BY purged_at
                LIMIT 1
                FOR UPDATE SKIP LOCKED
                """)
                .param("tenant", tenantId)
                .query(String.class).optional();
        if (sha256.isEmpty()) {
            return false;
        }
        storage.delete(BlobStorage.blobKey(tenantId, sha256.get()));
        jdbc.sql("UPDATE blob_purges SET object_deleted_at = :at WHERE tenant_id = :tenant AND sha256 = :sha256")
                .param("at", utc(clock.instant())).param("tenant", tenantId).param("sha256", sha256.get())
                .update();
        return true;
    }

    /** When each deleted version of a document lost its file (version id to time); absent = still there. */
    @Transactional(readOnly = true)
    public Map<Long, Instant> deletedVersions(String tenantId, long documentId) {
        Map<Long, Instant> deleted = new HashMap<>();
        jdbc.sql("SELECT version_id, purged_at FROM version_purges WHERE tenant_id = :tenant AND document_id = :document")
                .param("tenant", tenantId).param("document", documentId)
                .query((RowCallbackHandler) rs -> deleted.put(rs.getLong("version_id"),
                        rs.getObject("purged_at", OffsetDateTime.class).toInstant()));
        return deleted;
    }

    private static OffsetDateTime utc(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
