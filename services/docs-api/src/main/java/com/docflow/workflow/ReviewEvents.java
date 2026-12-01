package com.docflow.workflow;

import java.time.Instant;

/**
 * Domain events of the review workflow, published inside the transaction that caused them and
 * stored in the event publication registry (the outbox) until every listener has handled them.
 * They carry their tenant: listeners run later, on another thread, and must bind it themselves.
 */
public final class ReviewEvents {

    private ReviewEvents() {}

    /** Someone has a new task to decide (also after a delegation or an escalation). */
    public record TaskAssigned(String tenantId, long reviewId, long taskId, long documentId, String documentTitle,
            int versionNumber, String stepName, String assignee, String kind, Instant dueAt) {}

    /**
     * A review ended.
     *
     * @param outcome APPROVED (published), REJECTED or CANCELLED (withdrawn)
     */
    public record ReviewFinished(String tenantId, long reviewId, long documentId, String documentTitle, int versionNumber,
            String outcome, String decidedBy, String comment, String author, String submittedBy) {}
}
