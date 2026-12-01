package com.docflow.documents;

import com.docflow.audit.AuditEntity;
import com.docflow.audit.AuditTrail;
import com.docflow.shared.Actor;
import com.docflow.shared.CurrentTenant;
import com.docflow.shared.DocflowProperties;
import com.docflow.shared.Tenants;
import com.docflow.storage.BlobStorage;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Expires uploads that were started but never completed, and deletes their staged files.
 *
 * <ul>
 *   <li><b>Per tenant</b>: row-level security means a transaction only ever sees one tenant, so the
 *       job runs one transaction per tenant, as that tenant ({@link CurrentTenant#runAs}).</li>
 *   <li><b>Safe with several API instances</b>: {@code FOR UPDATE SKIP LOCKED} makes each instance
 *       take rows nobody else is working on, instead of waiting for them or expiring them twice.</li>
 *   <li><b>VERIFYING</b> uploads get a grace period: their "complete" may still be reading the file.
 *       Past it, the API that claimed them is assumed dead.</li>
 *   <li>Staged files are deleted after the commit: a failed delete leaves an orphaned object (harmless),
 *       never an upload that points at a deleted file.</li>
 * </ul>
 */
@Component
class UploadCleanupJob {

    private static final Logger log = LoggerFactory.getLogger(UploadCleanupJob.class);
    private static final int BATCH = 100;

    private record Expired(UUID id, String stagingKey, Long documentId) {}

    private final Tenants tenants;
    private final JdbcClient jdbc;
    private final AuditTrail audit;
    private final BlobStorage storage;
    private final DocflowProperties.Uploads limits;
    private final TransactionTemplate tx;
    private final Clock clock;

    UploadCleanupJob(Tenants tenants, JdbcClient jdbc, AuditTrail audit, BlobStorage storage, DocflowProperties props,
            PlatformTransactionManager transactionManager, Clock clock) {
        this.tenants = tenants;
        this.jdbc = jdbc;
        this.audit = audit;
        this.storage = storage;
        this.limits = props.uploads();
        this.tx = new TransactionTemplate(transactionManager);
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${docflow.uploads.cleanup-interval}")
    void scheduled() {
        int expired = expireAbandonedUploads();
        if (expired > 0) {
            log.info("Expired {} abandoned upload(s)", expired);
        }
    }

    /** @return how many uploads were expired (all tenants) */
    int expireAbandonedUploads() {
        int total = 0;
        for (Tenants.Tenant tenant : tenants.all()) {
            List<Expired> batch;
            do {
                batch = CurrentTenant.callAs(tenant.id(), () -> tx.execute(status -> expireBatch(tenant.id())));
                for (Expired upload : batch) {
                    if (upload.stagingKey() != null) {
                        deleteQuietly(upload.stagingKey());
                    }
                }
                total += batch.size();
            } while (batch.size() == BATCH);
        }
        return total;
    }

    private List<Expired> expireBatch(String tenantId) {
        Instant now = clock.instant();
        List<Expired> rows = jdbc.sql("""
                SELECT id, staging_key, document_id FROM uploads
                WHERE tenant_id = :tenant
                  AND ((status = 'PENDING' AND expires_at < :now) OR (status = 'VERIFYING' AND expires_at < :verifyingCutoff))
                ORDER BY expires_at
                LIMIT :batch
                FOR UPDATE SKIP LOCKED
                """)
                .param("tenant", tenantId)
                .param("now", OffsetDateTime.ofInstant(now, ZoneOffset.UTC))
                .param("verifyingCutoff", OffsetDateTime.ofInstant(now.minus(limits.verifyingGrace()), ZoneOffset.UTC))
                .param("batch", BATCH)
                .query((rs, row) -> new Expired(rs.getObject("id", UUID.class), rs.getString("staging_key"),
                        rs.getObject("document_id", Long.class)))
                .list();
        List<Expired> expired = new ArrayList<>();
        Actor system = Actor.system(tenantId);
        for (Expired upload : rows) {
            jdbc.sql("""
                    UPDATE uploads SET status = 'EXPIRED', finished_at = :now, version = version + 1
                    WHERE tenant_id = :tenant AND id = :id
                    """)
                    .param("now", OffsetDateTime.ofInstant(now, ZoneOffset.UTC))
                    .param("tenant", tenantId)
                    .param("id", upload.id())
                    .update();
            audit.record(system, "UPLOAD_EXPIRED", AuditEntity.UPLOAD, upload.id(), upload.documentId(), Map.of());
            expired.add(upload);
        }
        return expired;
    }

    private void deleteQuietly(String key) {
        try {
            storage.delete(key);
        } catch (RuntimeException e) {
            log.warn("Could not delete staged file {}: {}", key, e.getMessage());
        }
    }
}
