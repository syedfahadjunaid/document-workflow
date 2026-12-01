package com.docflow.workflow;

import com.docflow.shared.Actor;
import com.docflow.workflow.engine.Model;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * The {@code workflow_definitions} and {@code workflow_steps} tables: immutable, versioned
 * definitions. Plain SQL: a definition is written once and read as a whole.
 */
@Component
class WorkflowDefinitions {

    private final JdbcClient jdbc;

    WorkflowDefinitions(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    Optional<WorkflowDefinition> byId(String tenantId, long id) {
        return load(tenantId, "AND d.id = :id", Map.of("id", id)).stream().findFirst();
    }

    @Transactional(propagation = Propagation.MANDATORY)
    Optional<WorkflowDefinition> latest(String tenantId, String key) {
        return load(tenantId, """
                AND d.key = :key AND d.version = (SELECT MAX(version) FROM workflow_definitions
                                                  WHERE tenant_id = :tenant AND key = :key)""", Map.of("key", key))
                .stream().findFirst();
    }

    /** The latest version of every workflow of the tenant, by name. */
    @Transactional(propagation = Propagation.MANDATORY)
    List<WorkflowDefinition> allLatest(String tenantId) {
        return load(tenantId, """
                AND d.version = (SELECT MAX(version) FROM workflow_definitions x
                                 WHERE x.tenant_id = d.tenant_id AND x.key = d.key)""", Map.of());
    }

    @Transactional(propagation = Propagation.MANDATORY)
    List<WorkflowDefinition> versions(String tenantId, String key) {
        return load(tenantId, "AND d.key = :key", Map.of("key", key));
    }

    /**
     * Serializes version creation per (tenant, key) for the rest of the transaction, with a
     * transaction-scoped advisory lock: two admins saving at once queue up instead of colliding on
     * the version number. (The rows themselves can't be locked: the app may not UPDATE them.)
     */
    @Transactional(propagation = Propagation.MANDATORY)
    void lockKey(String tenantId, String key) {
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtext('workflow:' || :tenant || ':' || :key))")
                .param("tenant", tenantId).param("key", key)
                .query((RowCallbackHandler) rs -> { }); // the lock is the point, not the (void) result
    }

    @Transactional(propagation = Propagation.MANDATORY)
    long insert(Actor actor, String key, int version, String name, List<WorkflowDefinition.Step> steps, Instant now) {
        long id = jdbc.sql("""
                INSERT INTO workflow_definitions (tenant_id, key, version, name, created_by, created_at)
                VALUES (:tenant, :key, :version, :name, :by, :at)
                RETURNING id
                """)
                .param("tenant", actor.tenantId()).param("key", key).param("version", version).param("name", name)
                .param("by", actor.username()).param("at", OffsetDateTime.ofInstant(now, ZoneOffset.UTC))
                .query(Long.class).single();
        for (WorkflowDefinition.Step step : steps) {
            jdbc.sql("""
                    INSERT INTO workflow_steps (tenant_id, definition_id, number, name, approver_type, approver_value, mode,
                                                quorum, due_in_minutes, escalate_type, escalate_value)
                    VALUES (:tenant, :definition, :number, :name, :approverType, :approverValue, :mode, :quorum, :due,
                            :escalateType, :escalateValue)
                    """)
                    .param("tenant", actor.tenantId())
                    .param("definition", id)
                    .param("number", step.number())
                    .param("name", step.name())
                    .param("approverType", step.approvers().type().name())
                    .param("approverValue", step.approvers().value())
                    .param("mode", step.mode().name())
                    .param("quorum", step.quorum())
                    .param("due", step.dueIn() == null ? null : (int) step.dueIn().toMinutes())
                    .param("escalateType", step.escalateTo() == null ? null : step.escalateTo().type().name())
                    .param("escalateValue", step.escalateTo() == null ? null : step.escalateTo().value())
                    .update();
        }
        return id;
    }

    private List<WorkflowDefinition> load(String tenantId, String filter, Map<String, Object> params) {
        Map<Long, Header> headers = new LinkedHashMap<>();
        Map<Long, List<WorkflowDefinition.Step>> steps = new LinkedHashMap<>();
        var statement = jdbc.sql("""
                SELECT d.id, d.key, d.version, d.name, d.created_by, d.created_at,
                       s.number, s.name AS step_name, s.approver_type, s.approver_value, s.mode, s.quorum, s.due_in_minutes,
                       s.escalate_type, s.escalate_value
                FROM workflow_definitions d
                JOIN workflow_steps s ON s.tenant_id = d.tenant_id AND s.definition_id = d.id
                WHERE d.tenant_id = :tenant %s
                ORDER BY lower(d.name), d.key, d.version, s.number
                """.formatted(filter))
                .param("tenant", tenantId);
        for (Map.Entry<String, Object> param : params.entrySet()) {
            statement = statement.param(param.getKey(), param.getValue());
        }
        statement.query((ResultSet rs) -> {
            long id = rs.getLong("id");
            headers.computeIfAbsent(id, k -> header(rs));
            steps.computeIfAbsent(id, k -> new ArrayList<>()).add(step(rs));
        });
        return headers.values().stream()
                .map(h -> new WorkflowDefinition(h.id, h.key, h.version, h.name, h.createdBy, h.createdAt, steps.get(h.id)))
                .toList();
    }

    private record Header(long id, String key, int version, String name, String createdBy, Instant createdAt) {}

    private static Header header(ResultSet rs) {
        try {
            return new Header(rs.getLong("id"), rs.getString("key"), rs.getInt("version"), rs.getString("name"),
                    rs.getString("created_by"), rs.getObject("created_at", OffsetDateTime.class).toInstant());
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private static WorkflowDefinition.Step step(ResultSet rs) {
        try {
            Integer due = rs.getObject("due_in_minutes", Integer.class);
            String escalateType = rs.getString("escalate_type");
            return new WorkflowDefinition.Step(
                    rs.getInt("number"),
                    rs.getString("step_name"),
                    new ApproverRule(ApproverRule.Type.valueOf(rs.getString("approver_type")), rs.getString("approver_value")),
                    Model.StepMode.valueOf(rs.getString("mode")),
                    rs.getObject("quorum", Integer.class),
                    due == null ? null : Duration.ofMinutes(due),
                    escalateType == null ? null
                            : new ApproverRule(ApproverRule.Type.valueOf(escalateType), rs.getString("escalate_value")));
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }
}
