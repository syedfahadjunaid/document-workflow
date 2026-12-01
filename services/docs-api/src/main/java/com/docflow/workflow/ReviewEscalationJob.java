package com.docflow.workflow;

import com.docflow.shared.CurrentTenant;
import com.docflow.shared.Tenants;
import com.docflow.workflow.engine.WorkflowException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Escalates overdue review steps: their open tasks expire and the escalation approvers decide
 * instead. Runs per tenant (row-level security: one tenant per transaction), one review per
 * transaction, with {@code FOR UPDATE SKIP LOCKED} so several API instances share the work.
 */
@Component
class ReviewEscalationJob {

    private static final Logger log = LoggerFactory.getLogger(ReviewEscalationJob.class);
    private static final int MAX_PER_TENANT_AND_RUN = 100;

    private final Tenants tenants;
    private final ReviewService reviews;

    ReviewEscalationJob(Tenants tenants, ReviewService reviews) {
        this.tenants = tenants;
        this.reviews = reviews;
    }

    @Scheduled(fixedDelayString = "${docflow.reviews.escalation-interval}")
    void scheduled() {
        int escalated = escalateOverdue();
        if (escalated > 0) {
            log.info("Escalated {} overdue review step(s)", escalated);
        }
    }

    /** @return how many steps were escalated (all tenants) */
    int escalateOverdue() {
        int total = 0;
        for (Tenants.Tenant tenant : tenants.all()) {
            for (int i = 0; i < MAX_PER_TENANT_AND_RUN; i++) {
                boolean escalated;
                try {
                    escalated = CurrentTenant.callAs(tenant.id(), () -> reviews.escalateNextOverdue(tenant.id()));
                } catch (WorkflowException e) {
                    // Nobody to escalate to (not even an admin): leave it, try again next run.
                    log.warn("Couldn't escalate a review in tenant {}: {}", tenant.id(), e.getMessage());
                    break;
                }
                if (!escalated) {
                    break;
                }
                total++;
            }
        }
        return total;
    }
}
