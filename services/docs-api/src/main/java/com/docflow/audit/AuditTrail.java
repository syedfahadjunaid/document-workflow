package com.docflow.audit;

import com.docflow.shared.Actor;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The audit trail: an append-only record of who did what, when.
 *
 * <p>{@link #record} must run inside the transaction of the change it describes
 * ({@link Propagation#MANDATORY} fails fast otherwise): either both commit or neither does, so
 * there is never a change without its audit record, nor a record of a change that rolled back.
 * The table refuses UPDATE and DELETE (trigger + no privilege), so the trail can't be edited
 * after the fact.
 */
@Service
public class AuditTrail {

    /**
     * One audit event.
     *
     * @param documentId set for events about a document (and its versions, uploads and downloads)
     * @param details    what changed, as JSON (e.g. the old and new access list)
     */
    public record Event(long id, Instant occurredAt, String actor, String action, AuditEntity entityType, String entityId,
            Long documentId, JsonNode details) {}

    private final JdbcClient jdbc;
    private final JsonMapper json;
    private final Clock clock;

    public AuditTrail(JdbcClient jdbc, JsonMapper json, Clock clock) {
        this.jdbc = jdbc;
        this.json = json;
        this.clock = clock;
    }

    /**
     * @param action     what happened, e.g. "VERSION_ADDED" (UPPER_SNAKE_CASE)
     * @param documentId the document this is about, or null
     * @param details    serialised to JSON; keep it to facts a reviewer needs, never file contents
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void record(Actor actor, String action, AuditEntity entityType, Object entityId, Long documentId,
            Map<String, ?> details) {
        jdbc.sql("""
                INSERT INTO audit_events (tenant_id, occurred_at, actor, action, entity_type, entity_id, document_id, details)
                VALUES (:tenant, :occurredAt, :actor, :action, :entityType, :entityId, :documentId, CAST(:details AS jsonb))
                """)
                .param("tenant", actor.tenantId())
                .param("occurredAt", OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC))
                .param("actor", actor.username())
                .param("action", action)
                .param("entityType", entityType.name())
                .param("entityId", String.valueOf(entityId))
                .param("documentId", documentId)
                .param("details", json.writeValueAsString(details))
                .update();
    }

    /** The tenant's newest events, newest first; page with {@code beforeId} (the last id you got). */
    @Transactional(readOnly = true)
    public List<Event> recent(Actor actor, Long beforeId, int limit) {
        return jdbc.sql("""
                SELECT * FROM audit_events
                WHERE tenant_id = :tenant AND (CAST(:beforeId AS BIGINT) IS NULL OR id < :beforeId)
                ORDER BY id DESC
                LIMIT :limit
                """)
                .param("tenant", actor.tenantId())
                .param("beforeId", beforeId)
                .param("limit", Math.clamp(limit, 1, 200))
                .query(this::event)
                .list();
    }

    /** Everything that happened to one document, newest first. Callers check the reader may see it. */
    @Transactional(readOnly = true)
    public List<Event> forDocument(Actor actor, long documentId, int limit) {
        return jdbc.sql("""
                SELECT * FROM audit_events
                WHERE tenant_id = :tenant AND document_id = :documentId
                ORDER BY id DESC
                LIMIT :limit
                """)
                .param("tenant", actor.tenantId())
                .param("documentId", documentId)
                .param("limit", Math.clamp(limit, 1, 500))
                .query(this::event)
                .list();
    }

    private Event event(ResultSet rs, int row) throws SQLException {
        return new Event(
                rs.getLong("id"),
                rs.getObject("occurred_at", OffsetDateTime.class).toInstant(),
                rs.getString("actor"),
                rs.getString("action"),
                AuditEntity.valueOf(rs.getString("entity_type")),
                rs.getString("entity_id"),
                rs.getObject("document_id", Long.class), // null when the event isn't about a document
                json.readTree(rs.getString("details")));
    }
}
