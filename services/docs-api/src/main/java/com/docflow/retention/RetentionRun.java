package com.docflow.retention;

import com.docflow.documents.Document;
import com.docflow.documents.DocumentService;
import com.docflow.documents.VersionPurges;
import com.docflow.retention.RetentionDtos.DocumentRetention;
import com.docflow.retention.RetentionDtos.PolicyView;
import com.docflow.retention.RetentionDtos.RunResult;
import com.docflow.retention.RetentionDtos.ScheduledDeletion;
import com.docflow.shared.Actor;
import java.sql.Types;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Applies retention: deletes the files of replaced versions whose retention period is over.
 *
 * <p>A version is due when <em>all</em> of these hold:
 * <ul>
 *   <li>it has been replaced (a newer version exists), and isn't the current or the published one;</li>
 *   <li>a policy applies to its document's folder (the nearest one up the tree), and the version
 *       was replaced at least that many days ago;</li>
 *   <li>no active legal hold covers the document (on it, or on its folder or any folder above);</li>
 *   <li>its file wasn't deleted already.</li>
 * </ul>
 *
 * <p>Each deletion is its own short transaction: take the hold lock (shared), check the version is
 * still due (a hold may have arrived since the list was made), then delete it (see
 * {@link VersionPurges}, which also writes the audit event). Afterwards the bytes of files no
 * version uses any more are removed from object storage, one by one.
 *
 * <p>Call with the tenant bound ({@code CurrentTenant}): the scheduled job and the "run now"
 * endpoint both do.
 */
@Service
class RetentionRun {

    private static final int MAX_PER_RUN = 1000;
    private static final DateTimeFormatter DAY = DateTimeFormatter.ISO_LOCAL_DATE.withZone(ZoneOffset.UTC);

    /**
     * The due versions (see the class comment), optionally only one of them. Folder trees are walked
     * once: every folder with each of its ancestors, the nearest policy per folder, and the folders
     * under an active hold.
     */
    private static final String DUE = """
            WITH RECURSIVE chain AS (
                SELECT f.id AS folder_id, f.id AS ancestor_id, f.parent_id, 0 AS depth FROM folders f WHERE f.tenant_id = :tenant
              UNION ALL
                SELECT c.folder_id, p.id, p.parent_id, c.depth + 1
                FROM chain c JOIN folders p ON p.tenant_id = :tenant AND p.id = c.parent_id
            ),
            policy AS (
                SELECT DISTINCT ON (c.folder_id) c.folder_id, r.folder_id AS policy_folder_id, r.keep_replaced_days
                FROM chain c JOIN retention_policies r ON r.tenant_id = :tenant AND r.folder_id = c.ancestor_id
                ORDER BY c.folder_id, c.depth
            ),
            held_folder AS (
                SELECT DISTINCT c.folder_id
                FROM chain c JOIN legal_holds h ON h.tenant_id = :tenant AND h.folder_id = c.ancestor_id AND h.released_at IS NULL
            )
            SELECT v.id AS version_id, v.document_id, v.number, next.created_at AS replaced_at,
                   p.keep_replaced_days, p.policy_folder_id, pf.name AS policy_folder_name
            FROM document_versions v
            JOIN documents d ON d.tenant_id = v.tenant_id AND d.id = v.document_id
            JOIN document_versions next ON next.tenant_id = v.tenant_id AND next.document_id = v.document_id
                                       AND next.number = v.number + 1
            JOIN policy p ON p.folder_id = d.folder_id
            JOIN folders pf ON pf.tenant_id = :tenant AND pf.id = p.policy_folder_id
            WHERE v.tenant_id = :tenant
              AND (CAST(:only AS BIGINT) IS NULL OR v.id = :only)
              AND v.id <> d.current_version_id
              AND v.id IS DISTINCT FROM d.published_version_id
              AND next.created_at <= CAST(:now AS TIMESTAMPTZ) - make_interval(days => p.keep_replaced_days)
              AND NOT EXISTS (SELECT 1 FROM version_purges vp WHERE vp.tenant_id = v.tenant_id AND vp.version_id = v.id)
              AND d.folder_id NOT IN (SELECT folder_id FROM held_folder)
              AND NOT EXISTS (SELECT 1 FROM legal_holds h
                              WHERE h.tenant_id = d.tenant_id AND h.document_id = d.id AND h.released_at IS NULL)
            ORDER BY v.id
            LIMIT :limit
            """;

    private record Due(long versionId, long documentId, int number, Instant replacedAt, int keepDays, long policyFolderId,
            String policyFolderName) {}

    private final JdbcClient jdbc;
    private final VersionPurges purges;
    private final LegalHolds holds;
    private final RetentionPolicies policies;
    private final DocumentService documents;
    private final TransactionTemplate tx;
    private final Clock clock;

    RetentionRun(JdbcClient jdbc, VersionPurges purges, LegalHolds holds, RetentionPolicies policies, DocumentService documents,
            PlatformTransactionManager transactions, Clock clock) {
        this.jdbc = jdbc;
        this.purges = purges;
        this.holds = holds;
        this.policies = policies;
        this.documents = documents;
        this.tx = new TransactionTemplate(transactions);
        this.clock = clock;
    }

    /** Deletes everything that is due in the tenant, then removes the files nothing uses any more. */
    RunResult run(String tenantId) {
        Instant now = clock.instant();
        Actor system = Actor.system(tenantId);
        List<Due> due = tx.execute(status -> due(tenantId, now, null, MAX_PER_RUN));
        int deleted = 0;
        for (Due version : due) {
            Boolean done = tx.execute(status -> {
                holds.lockShared(tenantId);
                if (due(tenantId, now, version.versionId(), 1).isEmpty()) {
                    return false; // held, or deleted by someone else, since the list was made
                }
                return purges.purge(system, version.documentId(), version.versionId(), reason(version)).deleted();
            });
            if (Boolean.TRUE.equals(done)) {
                deleted++;
            }
        }
        int removed = 0;
        while (removed < MAX_PER_RUN && purges.deleteNextPurgedFile(tenantId)) {
            removed++;
        }
        return new RunResult(deleted, removed);
    }

    /** A document's retention: the policy that applies, the holds over it, and when its replaced files go (VIEW). */
    DocumentRetention ofDocument(Actor actor, long documentId) {
        return tx.execute(status -> {
            Document document = documents.visible(actor, documentId);
            Optional<PolicyView> policy = policies.effective(actor.tenantId(), document.getFolderId());
            List<ScheduledDeletion> scheduled = jdbc.sql("""
                    SELECT v.number, next.created_at AS replaced_at
                    FROM document_versions v
                    JOIN documents d ON d.tenant_id = v.tenant_id AND d.id = v.document_id
                    JOIN document_versions next ON next.tenant_id = v.tenant_id AND next.document_id = v.document_id
                                               AND next.number = v.number + 1
                    WHERE v.tenant_id = :tenant AND v.document_id = :document
                      AND v.id <> d.current_version_id AND v.id IS DISTINCT FROM d.published_version_id
                      AND NOT EXISTS (SELECT 1 FROM version_purges vp WHERE vp.tenant_id = v.tenant_id AND vp.version_id = v.id)
                    ORDER BY v.number
                    """)
                    .param("tenant", actor.tenantId()).param("document", documentId)
                    .query((rs, row) -> {
                        Instant replacedAt = rs.getObject("replaced_at", OffsetDateTime.class).toInstant();
                        return new ScheduledDeletion(rs.getInt("number"), replacedAt,
                                policy.map(p -> replacedAt.plus(Duration.ofDays(p.keepReplacedDays()))).orElse(null));
                    })
                    .list();
            return new DocumentRetention(documentId, policy.orElse(null), holds.coveringDocument(actor.tenantId(), document),
                    scheduled);
        });
    }

    private List<Due> due(String tenantId, Instant now, Long only, int limit) {
        return jdbc.sql(DUE)
                .param("tenant", tenantId)
                .param("only", only, Types.BIGINT)
                .param("now", OffsetDateTime.ofInstant(now, ZoneOffset.UTC))
                .param("limit", limit)
                .query((rs, row) -> new Due(rs.getLong("version_id"), rs.getLong("document_id"), rs.getInt("number"),
                        rs.getObject("replaced_at", OffsetDateTime.class).toInstant(), rs.getInt("keep_replaced_days"),
                        rs.getLong("policy_folder_id"), rs.getString("policy_folder_name")))
                .list();
    }

    /** Why, for the audit trail and the version's record. */
    private static String reason(Due version) {
        return "Retention policy of folder \"" + version.policyFolderName() + "\" (" + version.policyFolderId() + "): keep replaced "
                + "versions " + version.keepDays() + " day(s); version " + version.number() + " was replaced on "
                + DAY.format(version.replacedAt());
    }
}
