package com.docflow.retention;

import com.docflow.audit.AuditEntity;
import com.docflow.audit.AuditTrail;
import com.docflow.folders.FolderAccess;
import com.docflow.folders.Permission;
import com.docflow.retention.RetentionDtos.FolderRetention;
import com.docflow.retention.RetentionDtos.PolicyView;
import com.docflow.shared.Actor;
import com.docflow.shared.Errors;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Retention policies: set on a folder, they apply to it and every folder below it, unless a folder
 * closer down has its own (the nearest policy wins). Unlike access lists, there are no walls: a
 * folder with inheritance off still follows its ancestors' retention.
 */
@Service
@Transactional(readOnly = true)
class RetentionPolicies {

    /** Climbs from a folder to the root: each step one level up, with its distance. */
    static final String ANCESTORS = """
            WITH RECURSIVE up AS (
                SELECT f.id, f.parent_id, f.name, 0 AS depth FROM folders f WHERE f.tenant_id = :tenant AND f.id = :folder
              UNION ALL
                SELECT p.id, p.parent_id, p.name, up.depth + 1 FROM up JOIN folders p ON p.tenant_id = :tenant AND p.id = up.parent_id
            )
            """;

    private final JdbcClient jdbc;
    private final FolderAccess access;
    private final LegalHolds holds;
    private final AuditTrail audit;
    private final Clock clock;

    RetentionPolicies(JdbcClient jdbc, FolderAccess access, LegalHolds holds, AuditTrail audit, Clock clock) {
        this.jdbc = jdbc;
        this.access = access;
        this.holds = holds;
        this.audit = audit;
        this.clock = clock;
    }

    /** A folder's retention: its own policy, the one that applies, and the holds over it (VIEW). */
    FolderRetention ofFolder(Actor actor, long folderId) {
        access.require(actor, folderId, Permission.VIEW);
        return new FolderRetention(folderId, own(actor.tenantId(), folderId).orElse(null),
                effective(actor.tenantId(), folderId).orElse(null), holds.coveringFolder(actor.tenantId(), folderId));
    }

    /** Sets (or changes) the folder's policy (ADMIN). */
    @Transactional
    FolderRetention set(Actor actor, long folderId, int keepReplacedDays) {
        access.require(actor, folderId, Permission.VIEW); // 404 for a folder that doesn't exist
        Optional<PolicyView> before = own(actor.tenantId(), folderId);
        jdbc.sql("""
                INSERT INTO retention_policies (tenant_id, folder_id, keep_replaced_days, updated_by, updated_at)
                VALUES (:tenant, :folder, :days, :by, :at)
                ON CONFLICT (tenant_id, folder_id)
                DO UPDATE SET keep_replaced_days = EXCLUDED.keep_replaced_days, updated_by = EXCLUDED.updated_by,
                              updated_at = EXCLUDED.updated_at
                """)
                .param("tenant", actor.tenantId()).param("folder", folderId).param("days", keepReplacedDays)
                .param("by", actor.username()).param("at", utc(clock.instant()))
                .update();
        Map<String, Object> details = new HashMap<>();
        details.put("keepReplacedDays", keepReplacedDays);
        before.ifPresent(policy -> details.put("previousKeepReplacedDays", policy.keepReplacedDays()));
        audit.record(actor, "RETENTION_POLICY_SET", AuditEntity.FOLDER, folderId, null, details);
        return ofFolder(actor, folderId);
    }

    /** Removes the folder's own policy (ADMIN); an ancestor's may apply then. */
    @Transactional
    void remove(Actor actor, long folderId) {
        access.require(actor, folderId, Permission.VIEW);
        PolicyView before = own(actor.tenantId(), folderId)
                .orElseThrow(() -> new Errors.NotFoundException("Retention policy of folder", folderId));
        jdbc.sql("DELETE FROM retention_policies WHERE tenant_id = :tenant AND folder_id = :folder")
                .param("tenant", actor.tenantId()).param("folder", folderId)
                .update();
        audit.record(actor, "RETENTION_POLICY_REMOVED", AuditEntity.FOLDER, folderId, null,
                Map.of("previousKeepReplacedDays", before.keepReplacedDays()));
    }

    Optional<PolicyView> own(String tenantId, long folderId) {
        return jdbc.sql("""
                SELECT r.folder_id, f.name, r.keep_replaced_days, r.updated_by, r.updated_at
                FROM retention_policies r JOIN folders f ON f.tenant_id = r.tenant_id AND f.id = r.folder_id
                WHERE r.tenant_id = :tenant AND r.folder_id = :folder
                """)
                .param("tenant", tenantId).param("folder", folderId)
                .query(RetentionPolicies::policy).optional();
    }

    /** The policy that applies in a folder: the nearest one, from the folder itself upwards. */
    Optional<PolicyView> effective(String tenantId, long folderId) {
        return jdbc.sql(ANCESTORS + """
                SELECT r.folder_id, up.name, r.keep_replaced_days, r.updated_by, r.updated_at
                FROM up JOIN retention_policies r ON r.tenant_id = :tenant AND r.folder_id = up.id
                ORDER BY up.depth
                LIMIT 1
                """)
                .param("tenant", tenantId).param("folder", folderId)
                .query(RetentionPolicies::policy).optional();
    }

    private static PolicyView policy(ResultSet rs, int row) throws SQLException {
        return new PolicyView(rs.getLong("folder_id"), rs.getString("name"), rs.getInt("keep_replaced_days"),
                rs.getString("updated_by"), rs.getObject("updated_at", OffsetDateTime.class).toInstant());
    }

    private static OffsetDateTime utc(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
