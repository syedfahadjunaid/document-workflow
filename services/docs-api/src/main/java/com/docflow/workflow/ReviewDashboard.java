package com.docflow.workflow;

import com.docflow.shared.Actor;
import com.docflow.shared.Errors;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Numbers about reviews, for admins and auditors: who has how much waiting, how long decisions
 * take, and how reviews end. Computed in SQL on request ({@code percentile_cont} for medians), per
 * tenant (row-level security, and the tenant in every query anyway).
 *
 * <p>"Approval time" is from submitting a review to its approval; a decision's time is from the task
 * being assigned to it being decided (a delegate's clock starts when they get the task).
 */
@Service
@Transactional(readOnly = true)
class ReviewDashboard {

    /** Open tasks of one person right now. {@code overdue}: their step's deadline has passed. */
    record OpenTasks(String assignee, long open, long overdue, Instant oldestAssignedAt) {}

    /** One person's decisions in the period, and how long they took (hours). */
    record Approver(String assignee, long decided, long approved, long rejected, Double averageHours, Double medianHours) {}

    /**
     * One workflow's reviews: those finished in the period by outcome, those running now, and the
     * time from submission to approval (hours).
     */
    record WorkflowStats(String key, String name, long approved, long rejected, long withdrawn, long inProgress,
            Double averageApprovalHours, Double medianApprovalHours) {}

    /** Reviews finished in one week (weeks start on Monday, UTC). */
    record Week(Instant weekStart, long approved, long rejected, long withdrawn) {}

    record Totals(long openTasks, long overdueTasks, long reviewsInProgress, long reviewsFinished, Double averageApprovalHours) {}

    record Dashboard(int days, Instant since, Instant generatedAt, Totals totals, List<OpenTasks> openTasks,
            List<Approver> approvers, List<WorkflowStats> workflows, List<Week> weeks) {}

    private final JdbcClient jdbc;
    private final Clock clock;

    ReviewDashboard(JdbcClient jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    Dashboard of(Actor actor, int days) {
        if (days < 1 || days > 365) {
            throw Errors.BusinessRuleException.forField("invalid_period", "days", "Choose a period of 1 to 365 days.");
        }
        String tenant = actor.tenantId();
        Instant now = clock.instant();
        Instant since = now.minus(Duration.ofDays(days));

        List<OpenTasks> open = jdbc.sql("""
                SELECT t.assignee, count(*) AS open,
                       count(*) FILTER (WHERE i.current_step_due_at IS NOT NULL AND i.current_step_due_at < :now) AS overdue,
                       min(t.created_at) AS oldest
                FROM step_tasks t
                JOIN workflow_instances i ON i.tenant_id = t.tenant_id AND i.id = t.instance_id
                WHERE t.tenant_id = :tenant AND t.status = 'PENDING'
                GROUP BY t.assignee
                ORDER BY open DESC, oldest, t.assignee
                """)
                .param("tenant", tenant).param("now", utc(now))
                .query((rs, row) -> new OpenTasks(rs.getString("assignee"), rs.getLong("open"), rs.getLong("overdue"),
                        rs.getObject("oldest", OffsetDateTime.class).toInstant()))
                .list();

        List<Approver> approvers = jdbc.sql("""
                SELECT assignee, count(*) AS decided,
                       count(*) FILTER (WHERE status = 'APPROVED') AS approved,
                       count(*) FILTER (WHERE status = 'REJECTED') AS rejected,
                       avg(extract(epoch FROM decided_at - created_at)) / 3600 AS average_hours,
                       percentile_cont(0.5) WITHIN GROUP (ORDER BY extract(epoch FROM decided_at - created_at)) / 3600 AS median_hours
                FROM step_tasks
                WHERE tenant_id = :tenant AND status IN ('APPROVED', 'REJECTED') AND decided_at >= :since
                GROUP BY assignee
                ORDER BY decided DESC, assignee
                """)
                .param("tenant", tenant).param("since", utc(since))
                .query((rs, row) -> new Approver(rs.getString("assignee"), rs.getLong("decided"), rs.getLong("approved"),
                        rs.getLong("rejected"), hours(rs, "average_hours"), hours(rs, "median_hours")))
                .list();

        Map<String, WorkflowStats> workflows = new LinkedHashMap<>();
        jdbc.sql("""
                SELECT d.key, max(d.name) AS name,
                       count(*) FILTER (WHERE i.status = 'APPROVED' AND i.finished_at >= :since) AS approved,
                       count(*) FILTER (WHERE i.status = 'REJECTED' AND i.finished_at >= :since) AS rejected,
                       count(*) FILTER (WHERE i.status = 'CANCELLED' AND i.finished_at >= :since) AS withdrawn,
                       count(*) FILTER (WHERE i.status = 'IN_PROGRESS') AS in_progress,
                       avg(extract(epoch FROM i.finished_at - i.submitted_at))
                           FILTER (WHERE i.status = 'APPROVED' AND i.finished_at >= :since) / 3600 AS average_hours,
                       percentile_cont(0.5) WITHIN GROUP (ORDER BY extract(epoch FROM i.finished_at - i.submitted_at))
                           FILTER (WHERE i.status = 'APPROVED' AND i.finished_at >= :since) / 3600 AS median_hours
                FROM workflow_instances i
                JOIN workflow_definitions d ON d.tenant_id = i.tenant_id AND d.id = i.definition_id
                WHERE i.tenant_id = :tenant AND (i.status = 'IN_PROGRESS' OR i.finished_at >= :since)
                GROUP BY d.key
                ORDER BY d.key
                """)
                .param("tenant", tenant).param("since", utc(since))
                .query((RowCallbackHandler) rs -> workflows.put(rs.getString("key"), new WorkflowStats(rs.getString("key"),
                        rs.getString("name"), rs.getLong("approved"), rs.getLong("rejected"), rs.getLong("withdrawn"),
                        rs.getLong("in_progress"), hours(rs, "average_hours"),
                        hours(rs, "median_hours"))));

        List<Week> weeks = jdbc.sql("""
                SELECT date_trunc('week', finished_at AT TIME ZONE 'UTC') AT TIME ZONE 'UTC' AS week_start,
                       count(*) FILTER (WHERE status = 'APPROVED') AS approved,
                       count(*) FILTER (WHERE status = 'REJECTED') AS rejected,
                       count(*) FILTER (WHERE status = 'CANCELLED') AS withdrawn
                FROM workflow_instances
                WHERE tenant_id = :tenant AND finished_at >= :since
                GROUP BY 1
                ORDER BY 1
                """)
                .param("tenant", tenant).param("since", utc(since))
                .query((rs, row) -> new Week(rs.getObject("week_start", OffsetDateTime.class).toInstant(), rs.getLong("approved"),
                        rs.getLong("rejected"), rs.getLong("withdrawn")))
                .list();

        Totals totals = jdbc.sql("""
                SELECT (SELECT count(*) FROM step_tasks WHERE tenant_id = :tenant AND status = 'PENDING') AS open_tasks,
                       (SELECT count(*) FROM step_tasks t JOIN workflow_instances i ON i.tenant_id = t.tenant_id AND i.id = t.instance_id
                        WHERE t.tenant_id = :tenant AND t.status = 'PENDING' AND i.current_step_due_at < :now) AS overdue_tasks,
                       (SELECT count(*) FROM workflow_instances WHERE tenant_id = :tenant AND status = 'IN_PROGRESS') AS in_progress,
                       (SELECT count(*) FROM workflow_instances WHERE tenant_id = :tenant AND finished_at >= :since) AS finished,
                       (SELECT avg(extract(epoch FROM finished_at - submitted_at)) / 3600 FROM workflow_instances
                        WHERE tenant_id = :tenant AND status = 'APPROVED' AND finished_at >= :since) AS average_hours
                """)
                .param("tenant", tenant).param("now", utc(now)).param("since", utc(since))
                .query((rs, row) -> new Totals(rs.getLong("open_tasks"), rs.getLong("overdue_tasks"), rs.getLong("in_progress"),
                        rs.getLong("finished"), hours(rs, "average_hours")))
                .single();

        return new Dashboard(days, since, now, totals, open, approvers, List.copyOf(workflows.values()), weeks);
    }

    /** A number of hours, or null (no data). The driver won't turn Postgres's numeric into a Double by itself. */
    private static Double hours(java.sql.ResultSet rs, String column) throws java.sql.SQLException {
        double value = rs.getDouble(column);
        return rs.wasNull() ? null : value;
    }

        private static OffsetDateTime utc(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
