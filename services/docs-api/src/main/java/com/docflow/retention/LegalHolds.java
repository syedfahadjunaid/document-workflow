package com.docflow.retention;

import com.docflow.audit.AuditEntity;
import com.docflow.audit.AuditTrail;
import com.docflow.documents.Document;
import com.docflow.documents.DocumentService;
import com.docflow.folders.FolderAccess;
import com.docflow.folders.Permission;
import com.docflow.retention.RetentionDtos.HoldView;
import com.docflow.shared.Actor;
import com.docflow.shared.Errors;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Legal holds: while one is active, retention deletes nothing it covers. A hold on a folder covers
 * the folder, every folder below it and all their documents; a hold on a document covers that one.
 *
 * <p>Placing and releasing a hold take an exclusive lock per tenant; every deletion takes the same
 * lock shared and re-checks the holds first (see {@link RetentionRun}). So a deletion that was
 * already decided finishes before the hold counts, and once a hold has been placed, nothing it
 * covers is deleted any more.
 */
@Service
@Transactional(readOnly = true)
class LegalHolds {

    /** First key of the per-tenant lock between holds and deletions ("HOLD"). */
    static final int HOLD_LOCK = 0x484F4C44;

    private static final String SELECT = """
            SELECT h.id, h.folder_id, h.document_id, COALESCE(f.name, d.title) AS target_name, h.reason, h.placed_by,
                   h.placed_at, h.released_by, h.released_at, h.release_reason
            FROM legal_holds h
            LEFT JOIN folders f ON f.tenant_id = h.tenant_id AND f.id = h.folder_id
            LEFT JOIN documents d ON d.tenant_id = h.tenant_id AND d.id = h.document_id
            """;

    private final JdbcClient jdbc;
    private final FolderAccess access;
    private final DocumentService documents;
    private final AuditTrail audit;
    private final Clock clock;

    LegalHolds(JdbcClient jdbc, FolderAccess access, DocumentService documents, AuditTrail audit, Clock clock) {
        this.jdbc = jdbc;
        this.access = access;
        this.documents = documents;
        this.audit = audit;
        this.clock = clock;
    }

    /** Places a hold on a folder or a document (ADMIN). */
    @Transactional
    HoldView place(Actor actor, RetentionDtos.PlaceHold request) {
        if ((request.folderId() == null) == (request.documentId() == null)) {
            throw Errors.BusinessRuleException.forField("invalid_target", "folderId",
                    "A hold goes on exactly one folder or one document: give folderId or documentId.");
        }
        if (request.folderId() != null) {
            access.require(actor, request.folderId(), Permission.VIEW);
        } else {
            documents.visible(actor, request.documentId());
        }
        lockExclusively(actor.tenantId());
        long id = jdbc.sql("""
                INSERT INTO legal_holds (tenant_id, folder_id, document_id, reason, placed_by, placed_at)
                VALUES (:tenant, :folder, :document, :reason, :by, :at)
                RETURNING id
                """)
                .param("tenant", actor.tenantId())
                .param("folder", request.folderId(), java.sql.Types.BIGINT)
                .param("document", request.documentId(), java.sql.Types.BIGINT)
                .param("reason", request.reason().strip())
                .param("by", actor.username())
                .param("at", utc(clock.instant()))
                .query(Long.class).single();
        audit(actor, "LEGAL_HOLD_PLACED", request.folderId(), request.documentId(),
                Map.of("holdId", id, "reason", request.reason().strip()));
        return byId(actor.tenantId(), id).orElseThrow();
    }

    /** Releases an active hold (ADMIN): retention may delete what it covered again. */
    @Transactional
    HoldView release(Actor actor, long holdId, String reason) {
        HoldView hold = byId(actor.tenantId(), holdId).orElseThrow(() -> new Errors.NotFoundException("Legal hold", holdId));
        lockExclusively(actor.tenantId());
        int released = jdbc.sql("""
                UPDATE legal_holds SET released_by = :by, released_at = :at, release_reason = :reason
                WHERE tenant_id = :tenant AND id = :id AND released_at IS NULL
                """)
                .param("by", actor.username()).param("at", utc(clock.instant())).param("reason", reason.strip())
                .param("tenant", actor.tenantId()).param("id", holdId)
                .update();
        if (released == 0) {
            throw new Errors.ConflictException("hold_released", "This legal hold was released already.");
        }
        audit(actor, "LEGAL_HOLD_RELEASED", hold.folderId(), hold.documentId(), Map.of("holdId", holdId, "reason", reason.strip()));
        return byId(actor.tenantId(), holdId).orElseThrow();
    }

    /** Every hold of the tenant (active ones first, newest first), for admins and auditors. */
    List<HoldView> all(String tenantId, boolean includeReleased) {
        return jdbc.sql(SELECT + """
                WHERE h.tenant_id = :tenant AND (:all OR h.released_at IS NULL)
                ORDER BY h.released_at IS NOT NULL, h.placed_at DESC, h.id DESC
                """)
                .param("tenant", tenantId).param("all", includeReleased)
                .query(LegalHolds::hold).list();
    }

    /** Active holds on this folder or any folder above it. */
    List<HoldView> coveringFolder(String tenantId, long folderId) {
        return jdbc.sql(RetentionPolicies.ANCESTORS + """
                , active AS (SELECT * FROM legal_holds WHERE tenant_id = :tenant AND released_at IS NULL)
                SELECT h.id, h.folder_id, h.document_id, up.name AS target_name, h.reason, h.placed_by, h.placed_at,
                       h.released_by, h.released_at, h.release_reason
                FROM up JOIN active h ON h.folder_id = up.id
                ORDER BY up.depth, h.id
                """)
                .param("tenant", tenantId).param("folder", folderId)
                .query(LegalHolds::hold).list();
    }

    /** Active holds covering a document: on itself, or on its folder or any folder above it. */
    List<HoldView> coveringDocument(String tenantId, Document document) {
        List<HoldView> holds = new java.util.ArrayList<>(jdbc.sql(SELECT
                        + "WHERE h.tenant_id = :tenant AND h.document_id = :document AND h.released_at IS NULL ORDER BY h.id")
                .param("tenant", tenantId).param("document", document.getId())
                .query(LegalHolds::hold).list());
        holds.addAll(coveringFolder(tenantId, document.getFolderId()));
        return holds;
    }

    /** Holds the tenant's hold lock shared: deletions run in parallel, but never while a hold changes. */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    void lockShared(String tenantId) {
        jdbc.sql("SELECT pg_advisory_xact_lock_shared(:key, hashtext(:tenant))")
                .param("key", HOLD_LOCK).param("tenant", tenantId)
                .query((RowCallbackHandler) rs -> { });
    }

    private void lockExclusively(String tenantId) {
        jdbc.sql("SELECT pg_advisory_xact_lock(:key, hashtext(:tenant))")
                .param("key", HOLD_LOCK).param("tenant", tenantId)
                .query((RowCallbackHandler) rs -> { });
    }

    private Optional<HoldView> byId(String tenantId, long id) {
        return jdbc.sql(SELECT + "WHERE h.tenant_id = :tenant AND h.id = :id")
                .param("tenant", tenantId).param("id", id)
                .query(LegalHolds::hold).optional();
    }

    private void audit(Actor actor, String action, Long folderId, Long documentId, Map<String, Object> details) {
        if (folderId != null) {
            audit.record(actor, action, AuditEntity.FOLDER, folderId, null, details);
        } else {
            audit.record(actor, action, AuditEntity.DOCUMENT, documentId, documentId, details);
        }
    }

    private static HoldView hold(ResultSet rs, int row) throws SQLException {
        Long folderId = rs.getObject("folder_id", Long.class);
        OffsetDateTime releasedAt = rs.getObject("released_at", OffsetDateTime.class);
        return new HoldView(rs.getLong("id"), folderId != null ? "FOLDER" : "DOCUMENT", folderId,
                rs.getObject("document_id", Long.class), rs.getString("target_name"), rs.getString("reason"),
                rs.getString("placed_by"), rs.getObject("placed_at", OffsetDateTime.class).toInstant(),
                rs.getString("released_by"), releasedAt == null ? null : releasedAt.toInstant(), rs.getString("release_reason"));
    }

    private static OffsetDateTime utc(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
