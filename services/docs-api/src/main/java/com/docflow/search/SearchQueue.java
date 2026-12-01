package com.docflow.search;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * The {@code search_queue} table: the search index's outbox. Triggers add a document in the same
 * transaction as any change to it (and when its file's text is ready); each row carries a
 * {@code change} number that grows with every new change.
 *
 * <p>The indexer works in three short steps, never holding a lock while it talks to OpenSearch:
 * <ol>
 *   <li>{@link #claim}: reserve a batch of due rows ({@code FOR UPDATE SKIP LOCKED}, so two
 *       instances never take the same rows), remembering each row's change number;</li>
 *   <li>read the documents' current state and send it to OpenSearch (no transaction open);</li>
 *   <li>{@link #indexed}: delete each row, <em>unless its change number moved on meanwhile</em>.
 *       Then the document changed while it was being indexed, so it stays queued and is indexed
 *       again with the newer state. No change can get lost between reading and writing.</li>
 * </ol>
 */
@Component
@Transactional
class SearchQueue {

    /** A reserved row: the document, the change number seen when claiming, and earlier failed attempts. */
    record Claimed(long documentId, long change, int attempts) {}

    private static final Duration FIRST_RETRY = Duration.ofSeconds(5);
    private static final Duration LONGEST_PAUSE = Duration.ofMinutes(10);

    private final JdbcClient jdbc;

    SearchQueue(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Reserves up to {@code limit} due rows, oldest change first, until {@code reservedUntil}. */
    List<Claimed> claim(String tenantId, int limit, Instant now, Instant reservedUntil) {
        return jdbc.sql("""
                UPDATE search_queue q SET not_before = :reservedUntil
                WHERE q.tenant_id = :tenant AND q.document_id IN (
                    SELECT document_id FROM search_queue
                    WHERE tenant_id = :tenant AND (not_before IS NULL OR not_before <= :now)
                    ORDER BY change
                    LIMIT :limit
                    FOR UPDATE SKIP LOCKED)
                RETURNING q.document_id, q.change, q.attempts
                """)
                .param("tenant", tenantId)
                .param("now", utc(now))
                .param("reservedUntil", utc(reservedUntil))
                .param("limit", limit)
                .query((rs, row) -> new Claimed(rs.getLong("document_id"), rs.getLong("change"), rs.getInt("attempts")))
                .list();
    }

    /**
     * These documents are in the index now. Each row goes, unless the document changed again since
     * it was claimed: then it's due again right away. (Rows in id order, like the triggers lock them.)
     */
    void indexed(String tenantId, List<Claimed> done) {
        for (Claimed claimed : sorted(done)) {
            int deleted = jdbc.sql("DELETE FROM search_queue WHERE tenant_id = :tenant AND document_id = :id AND change = :change")
                    .param("tenant", tenantId)
                    .param("id", claimed.documentId())
                    .param("change", claimed.change())
                    .update();
            if (deleted == 0) {
                jdbc.sql("""
                        UPDATE search_queue SET not_before = NULL, attempts = 0, last_error = NULL
                        WHERE tenant_id = :tenant AND document_id = :id
                        """)
                        .param("tenant", tenantId)
                        .param("id", claimed.documentId())
                        .update();
            }
        }
    }

    /** Not indexed, through no fault of theirs (e.g. the index had to be created first): due again now. */
    void release(String tenantId, List<Claimed> claimed) {
        for (Claimed row : sorted(claimed)) {
            jdbc.sql("UPDATE search_queue SET not_before = NULL WHERE tenant_id = :tenant AND document_id = :id")
                    .param("tenant", tenantId)
                    .param("id", row.documentId())
                    .update();
        }
    }

    /** Indexing failed: try again later, after a pause that doubles with every failure (5 s up to 10 min). */
    void failed(String tenantId, List<Claimed> claimed, String error, Instant now) {
        for (Claimed row : sorted(claimed)) {
            jdbc.sql("""
                    UPDATE search_queue SET attempts = attempts + 1, last_error = :error, not_before = :retryAt
                    WHERE tenant_id = :tenant AND document_id = :id
                    """)
                    .param("tenant", tenantId)
                    .param("id", row.documentId())
                    .param("error", error.length() > 1000 ? error.substring(0, 1000) : error)
                    .param("retryAt", utc(now.plus(pauseAfter(row.attempts() + 1))))
                    .update();
        }
    }

    /** Queues every one of the tenant's documents (a new, empty index needs them all). */
    int enqueueAll(String tenantId) {
        return jdbc.sql("""
                INSERT INTO search_queue (tenant_id, document_id, change)
                SELECT tenant_id, id, nextval('search_queue_changes') FROM documents WHERE tenant_id = :tenant ORDER BY id
                ON CONFLICT (tenant_id, document_id) DO UPDATE SET change = EXCLUDED.change
                """)
                .param("tenant", tenantId)
                .update();
    }

    @Transactional(readOnly = true)
    long size(String tenantId) {
        return jdbc.sql("SELECT count(*) FROM search_queue WHERE tenant_id = :tenant")
                .param("tenant", tenantId).query(Long.class).single();
    }

    /** How many queued documents failed at least once since they were queued. */
    @Transactional(readOnly = true)
    long failing(String tenantId) {
        return jdbc.sql("SELECT count(*) FROM search_queue WHERE tenant_id = :tenant AND attempts > 0")
                .param("tenant", tenantId).query(Long.class).single();
    }

    @Transactional(readOnly = true)
    boolean contains(String tenantId, long documentId) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM search_queue WHERE tenant_id = :tenant AND document_id = :id)")
                .param("tenant", tenantId).param("id", documentId).query(Boolean.class).single();
    }

    static Duration pauseAfter(int failures) {
        Duration pause = FIRST_RETRY.multipliedBy(1L << Math.min(Math.max(failures - 1, 0), 20));
        return pause.compareTo(LONGEST_PAUSE) > 0 ? LONGEST_PAUSE : pause;
    }

    private static List<Claimed> sorted(List<Claimed> claimed) {
        return claimed.stream().sorted(Comparator.comparingLong(Claimed::documentId)).toList();
    }

    private static OffsetDateTime utc(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
