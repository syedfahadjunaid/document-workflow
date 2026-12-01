package com.docflow.documents;

import com.docflow.storage.BlobStorage;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * The {@code blobs} table: which file contents (by SHA-256) a tenant already stores. Plain SQL,
 * because the one write is an idempotent {@code INSERT ... ON CONFLICT DO NOTHING}.
 *
 * <p>A blob row is forever, but its bytes may have been deleted by retention ({@code blob_purges},
 * see {@link VersionPurges}); such content counts as not stored, and uploading it again restores it.
 */
@Component
class Blobs {

    /** First key of the advisory lock per stored file ("BLOB"), shared with {@link VersionPurges}. */
    private static final int BLOB_LOCK = 0x424C4F42;

    /** Content the tenant has a record of: its size, and whether its bytes were deleted by retention. */
    record Stored(long sizeBytes, boolean deleted) {}

    private final JdbcClient jdbc;

    Blobs(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** What's known about this content, if the tenant ever stored it. */
    @Transactional(propagation = Propagation.MANDATORY)
    Optional<Stored> find(String tenantId, String sha256) {
        return jdbc.sql("""
                SELECT b.size_bytes,
                       EXISTS (SELECT 1 FROM blob_purges p WHERE p.tenant_id = b.tenant_id AND p.sha256 = b.sha256) AS deleted
                FROM blobs b
                WHERE b.tenant_id = :tenant AND b.sha256 = :sha256
                """)
                .param("tenant", tenantId)
                .param("sha256", sha256)
                .query((rs, row) -> new Stored(rs.getLong("size_bytes"), rs.getBoolean("deleted")))
                .optional();
    }

    /**
     * Records that the content is stored. Two uploads of the same file can finish at the same
     * moment; both may insert, and the second insert simply does nothing.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    void record(String tenantId, String sha256, long sizeBytes, Instant now) {
        jdbc.sql("""
                INSERT INTO blobs (tenant_id, sha256, size_bytes, object_key, created_at)
                VALUES (:tenant, :sha256, :size, :key, :at)
                ON CONFLICT (tenant_id, sha256) DO NOTHING
                """)
                .param("tenant", tenantId)
                .param("sha256", sha256)
                .param("size", sizeBytes)
                .param("key", BlobStorage.blobKey(tenantId, sha256))
                .param("at", OffsetDateTime.ofInstant(now, ZoneOffset.UTC))
                .update();
    }

    /**
     * Locks this content until the transaction ends: a new version using it and retention deciding
     * to delete it can't interleave (one sees the other's committed result).
     */
    @Transactional(propagation = Propagation.MANDATORY)
    void lock(String tenantId, String sha256) {
        jdbc.sql("SELECT pg_advisory_xact_lock(:key, hashtext(:tenant || '/' || :sha256))")
                .param("key", BLOB_LOCK).param("tenant", tenantId).param("sha256", sha256)
                .query((RowCallbackHandler) rs -> { });
    }

    @Transactional(propagation = Propagation.MANDATORY)
    boolean isDeleted(String tenantId, String sha256) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM blob_purges WHERE tenant_id = :tenant AND sha256 = :sha256)")
                .param("tenant", tenantId).param("sha256", sha256)
                .query(Boolean.class).single();
    }

    /**
     * The content is stored again (a new upload of it): no longer deleted. Waits if retention is
     * removing its old bytes right now (that holds the row). The extracted text is read again (trigger).
     */
    @Transactional(propagation = Propagation.MANDATORY)
    void restore(String tenantId, String sha256) {
        jdbc.sql("DELETE FROM blob_purges WHERE tenant_id = :tenant AND sha256 = :sha256")
                .param("tenant", tenantId).param("sha256", sha256)
                .update();
    }
}
