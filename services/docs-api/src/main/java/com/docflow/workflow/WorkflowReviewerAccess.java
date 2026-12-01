package com.docflow.workflow;

import com.docflow.documents.ReviewerAccess;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Anyone who has (or had) a task in a review of a document may read that document, even without
 * permission on its folder. Runs inside the caller's transaction, so row-level security keeps it
 * to the caller's tenant.
 */
@Component
class WorkflowReviewerAccess implements ReviewerAccess {

    private final JdbcClient jdbc;

    WorkflowReviewerAccess(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public boolean isReviewer(String tenantId, String username, long documentId) {
        return jdbc.sql("""
                SELECT EXISTS (
                    SELECT 1 FROM step_tasks t
                    JOIN workflow_instances i ON i.tenant_id = t.tenant_id AND i.id = t.instance_id
                    WHERE t.tenant_id = :tenant AND t.assignee = :username AND i.document_id = :document)
                """)
                .param("tenant", tenantId)
                .param("username", username)
                .param("document", documentId)
                .query(Boolean.class)
                .single();
    }
}
