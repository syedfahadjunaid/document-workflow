package com.docflow.documents.scanning;

import com.docflow.audit.AuditEntity;
import com.docflow.audit.AuditTrail;
import com.docflow.shared.Actor;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * The {@code blob_scans} table: what ClamAV said about each stored file, and the background
 * scanner's to-do list (PENDING: files stored before scanning existed).
 */
@Component
@Transactional
public class VirusScans {

    /** One file's scan. {@code signature} only when INFECTED. */
    public record Scan(String sha256, ScanStatus status, String signature, String engine, Instant scannedAt) {}

    /** A file whose versions are quarantined, for the compliance view. */
    public record Quarantined(long documentId, String title, int versionNumber, String sha256, String signature,
            Instant scannedAt) {}

    private final JdbcClient jdbc;
    private final AuditTrail audit;

    VirusScans(JdbcClient jdbc, AuditTrail audit) {
        this.jdbc = jdbc;
        this.audit = audit;
    }

    @Transactional(readOnly = true)
    public Optional<Scan> of(String tenantId, String sha256) {
        return Optional.ofNullable(of(tenantId, List.of(sha256)).get(sha256));
    }

    @Transactional(readOnly = true)
    public Map<String, Scan> of(String tenantId, Collection<String> sha256s) {
        Map<String, Scan> scans = new HashMap<>();
        if (sha256s.isEmpty()) {
            return scans;
        }
        jdbc.sql("SELECT sha256, status, signature, engine, scanned_at FROM blob_scans WHERE tenant_id = :tenant AND sha256 IN (:sha256s)")
                .param("tenant", tenantId).param("sha256s", sha256s)
                .query((RowCallbackHandler) rs -> scans.put(rs.getString("sha256"), scan(rs)));
        return scans;
    }

    /** ClamAV found nothing in this stored file (a new upload's, or a background scan). */
    @Transactional(propagation = Propagation.MANDATORY)
    public void recordClean(String tenantId, String sha256, String engine, Instant now) {
        jdbc.sql("""
                INSERT INTO blob_scans (tenant_id, sha256, status, engine, scanned_at)
                VALUES (:tenant, :sha256, 'CLEAN', :engine, :at)
                ON CONFLICT (tenant_id, sha256) DO UPDATE
                SET status = 'CLEAN', signature = NULL, engine = EXCLUDED.engine, scanned_at = EXCLUDED.scanned_at, not_before = NULL
                """)
                .param("tenant", tenantId).param("sha256", sha256).param("engine", engine).param("at", utc(now))
                .update();
    }

    /**
     * ClamAV found {@code signature} in this stored file: it's quarantined. Every document with a
     * version of it gets a {@code FILE_QUARANTINED} audit event.
     */
    public void recordInfected(Actor actor, String sha256, String signature, String engine, Instant now) {
        String tenant = actor.tenantId();
        jdbc.sql("""
                INSERT INTO blob_scans (tenant_id, sha256, status, signature, engine, scanned_at)
                VALUES (:tenant, :sha256, 'INFECTED', :signature, :engine, :at)
                ON CONFLICT (tenant_id, sha256) DO UPDATE
                SET status = 'INFECTED', signature = EXCLUDED.signature, engine = EXCLUDED.engine,
                    scanned_at = EXCLUDED.scanned_at, not_before = NULL
                """)
                .param("tenant", tenant).param("sha256", sha256).param("signature", signature).param("engine", engine)
                .param("at", utc(now))
                .update();
        List<Long> documents = jdbc.sql("""
                SELECT DISTINCT document_id FROM document_versions
                WHERE tenant_id = :tenant AND blob_sha256 = :sha256 ORDER BY document_id
                """)
                .param("tenant", tenant).param("sha256", sha256).query(Long.class).list();
        for (long document : documents) {
            audit.record(actor, "FILE_QUARANTINED", AuditEntity.DOCUMENT, document, document,
                    Map.of("sha256", sha256, "signature", signature, "engine", engine));
        }
    }

    /** Reserves the oldest file never scanned, whose bytes still exist, until {@code reservedUntil}. */
    public Optional<String> claimNextPending(String tenantId, Instant now, Instant reservedUntil) {
        return jdbc.sql("""
                UPDATE blob_scans s SET not_before = :reservedUntil
                WHERE s.tenant_id = :tenant AND s.sha256 IN (
                    SELECT p.sha256 FROM blob_scans p
                    WHERE p.tenant_id = :tenant AND p.status = 'PENDING' AND (p.not_before IS NULL OR p.not_before <= :now)
                      AND NOT EXISTS (SELECT 1 FROM blob_purges g WHERE g.tenant_id = p.tenant_id AND g.sha256 = p.sha256)
                    ORDER BY p.created_at, p.sha256
                    LIMIT 1
                    FOR UPDATE SKIP LOCKED)
                RETURNING s.sha256
                """)
                .param("tenant", tenantId).param("now", utc(now)).param("reservedUntil", utc(reservedUntil))
                .query(String.class).optional();
    }

    /** ClamAV couldn't be reached: try this file again after {@code retryAt}. */
    public void retryLater(String tenantId, String sha256, Instant retryAt) {
        jdbc.sql("""
                UPDATE blob_scans SET attempts = attempts + 1, not_before = :retryAt
                WHERE tenant_id = :tenant AND sha256 = :sha256 AND status = 'PENDING'
                """)
                .param("tenant", tenantId).param("sha256", sha256).param("retryAt", utc(retryAt))
                .update();
    }

    /**
     * How many stored files have each status (every status present). Files whose bytes retention
     * deleted don't count: there is nothing left to scan (the background job skips them), and if the
     * same content is uploaded again, that upload is scanned.
     */
    @Transactional(readOnly = true)
    public Map<ScanStatus, Long> counts(String tenantId) {
        Map<ScanStatus, Long> counts = new EnumMap<>(ScanStatus.class);
        for (ScanStatus status : ScanStatus.values()) {
            counts.put(status, 0L);
        }
        jdbc.sql("""
                SELECT s.status, count(*) AS n FROM blob_scans s
                WHERE s.tenant_id = :tenant
                  AND NOT EXISTS (SELECT 1 FROM blob_purges p WHERE p.tenant_id = s.tenant_id AND p.sha256 = s.sha256)
                GROUP BY s.status
                """)
                .param("tenant", tenantId)
                .query((RowCallbackHandler) rs -> counts.put(ScanStatus.valueOf(rs.getString("status")), rs.getLong("n")));
        return counts;
    }

    /** Every version whose file is quarantined, newest finding first. */
    @Transactional(readOnly = true)
    public List<Quarantined> quarantined(String tenantId) {
        return jdbc.sql("""
                SELECT v.document_id, d.title, v.number, s.sha256, s.signature, s.scanned_at
                FROM blob_scans s
                JOIN document_versions v ON v.tenant_id = s.tenant_id AND v.blob_sha256 = s.sha256
                JOIN documents d ON d.tenant_id = v.tenant_id AND d.id = v.document_id
                WHERE s.tenant_id = :tenant AND s.status = 'INFECTED'
                ORDER BY s.scanned_at DESC, v.document_id, v.number
                """)
                .param("tenant", tenantId)
                .query((rs, row) -> new Quarantined(rs.getLong("document_id"), rs.getString("title"), rs.getInt("number"),
                        rs.getString("sha256"), rs.getString("signature"), rs.getObject("scanned_at", OffsetDateTime.class).toInstant()))
                .list();
    }

    private static Scan scan(ResultSet rs) throws SQLException {
        OffsetDateTime scannedAt = rs.getObject("scanned_at", OffsetDateTime.class);
        return new Scan(rs.getString("sha256"), ScanStatus.valueOf(rs.getString("status")), rs.getString("signature"),
                rs.getString("engine"), scannedAt == null ? null : scannedAt.toInstant());
    }

    private static OffsetDateTime utc(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
