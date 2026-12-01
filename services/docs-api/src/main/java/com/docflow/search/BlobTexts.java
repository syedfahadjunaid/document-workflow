package com.docflow.search;

import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * The {@code blob_texts} table: the text extracted from each stored file, and the extraction
 * worker's to-do list (status PENDING). A trigger adds a row for every new file.
 *
 * <p>The worker claims one file at a time ({@code FOR UPDATE SKIP LOCKED}, so several API
 * instances never read the same file) and reserves it for a while ({@code not_before}). Then,
 * outside any transaction, it reads the file and asks Tika; finally it stores the outcome. If the
 * worker dies in between, the reservation runs out and another one takes over.
 */
@Component
@Transactional
class BlobTexts {

    /** A file the worker reserved: its hash, its size, and how many attempts were made before. */
    record Claim(String sha256, long sizeBytes, int attempts) {}

    /** What's known about a file's text. {@code content} only when DONE. */
    record Text(String sha256, TextStatus status, String content, Integer characters, boolean truncated, String failure) {}

    private final JdbcClient jdbc;

    BlobTexts(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Reserves the oldest file that is due, until {@code reservedUntil}. Empty: nothing to do. */
    Optional<Claim> claimNext(String tenantId, Instant now, Instant reservedUntil) {
        return jdbc.sql("""
                UPDATE blob_texts t SET not_before = :reservedUntil
                FROM blobs b
                WHERE b.tenant_id = t.tenant_id AND b.sha256 = t.sha256
                  AND t.tenant_id = :tenant AND t.sha256 IN (
                      SELECT sha256 FROM blob_texts
                      WHERE tenant_id = :tenant AND status = 'PENDING' AND (not_before IS NULL OR not_before <= :now)
                        AND sha256 IN (SELECT sha256 FROM blob_scans WHERE tenant_id = :tenant AND status = 'CLEAN')
                      ORDER BY created_at, sha256
                      LIMIT 1
                      FOR UPDATE SKIP LOCKED)
                RETURNING t.sha256, b.size_bytes, t.attempts
                """)
                .param("tenant", tenantId)
                .param("now", utc(now))
                .param("reservedUntil", utc(reservedUntil))
                .query((rs, row) -> new Claim(rs.getString("sha256"), rs.getLong("size_bytes"), rs.getInt("attempts")))
                .optional();
    }

    /**
     * Stores the outcome (DONE with the text, EMPTY or FAILED with the reason). Changing the status
     * fires a trigger that queues every document whose current version is this file, so the index
     * gets the text.
     */
    void finish(String tenantId, String sha256, TextStatus status, String content, boolean truncated, String failure,
            Instant now) {
        jdbc.sql("""
                UPDATE blob_texts
                SET status = :status, content = :content, characters = :characters, truncated = :truncated,
                    failure = :failure, attempts = attempts + 1, not_before = NULL, finished_at = :now
                WHERE tenant_id = :tenant AND sha256 = :sha256 AND status = 'PENDING'
                """)
                .param("tenant", tenantId)
                .param("sha256", sha256)
                .param("status", status.name())
                .param("content", content, Types.VARCHAR)
                .param("characters", content == null ? null : content.length(), Types.INTEGER)
                .param("truncated", truncated)
                .param("failure", failure, Types.VARCHAR)
                .param("now", utc(now))
                .update();
    }

    /** The attempt failed for a reason that may pass (Tika unreachable): try again after {@code retryAt}. */
    void retryLater(String tenantId, String sha256, Instant retryAt) {
        jdbc.sql("""
                UPDATE blob_texts SET attempts = attempts + 1, not_before = :retryAt
                WHERE tenant_id = :tenant AND sha256 = :sha256 AND status = 'PENDING'
                """)
                .param("tenant", tenantId)
                .param("sha256", sha256)
                .param("retryAt", utc(retryAt))
                .update();
    }

    /** What's known about these files, by hash. A file without a row yet is simply missing. */
    @Transactional(readOnly = true)
    Map<String, Text> of(String tenantId, Collection<String> sha256s) {
        Map<String, Text> texts = new HashMap<>();
        if (sha256s.isEmpty()) {
            return texts;
        }
        jdbc.sql("""
                SELECT sha256, status, content, characters, truncated, failure FROM blob_texts
                WHERE tenant_id = :tenant AND sha256 IN (:sha256s)
                """)
                .param("tenant", tenantId)
                .param("sha256s", sha256s)
                .query((RowCallbackHandler) rs -> texts.put(rs.getString("sha256"), new Text(rs.getString("sha256"),
                        TextStatus.valueOf(rs.getString("status")), rs.getString("content"),
                        rs.getObject("characters", Integer.class), rs.getBoolean("truncated"), rs.getString("failure"))));
        return texts;
    }

    /** How many files have each status (every status present, 0 if none). */
    @Transactional(readOnly = true)
    Map<TextStatus, Long> counts(String tenantId) {
        Map<TextStatus, Long> counts = new EnumMap<>(TextStatus.class);
        for (TextStatus status : TextStatus.values()) {
            counts.put(status, 0L);
        }
        jdbc.sql("SELECT status, count(*) AS n FROM blob_texts WHERE tenant_id = :tenant GROUP BY status")
                .param("tenant", tenantId)
                .query((RowCallbackHandler) rs -> counts.put(TextStatus.valueOf(rs.getString("status")), rs.getLong("n")));
        return counts;
    }

    private static OffsetDateTime utc(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
