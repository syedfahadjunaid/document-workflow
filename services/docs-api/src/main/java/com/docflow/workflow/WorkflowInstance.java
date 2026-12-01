package com.docflow.workflow;

import com.docflow.shared.Actor;
import com.docflow.workflow.engine.Model;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Instant;
import org.hibernate.annotations.TenantId;

/**
 * One review of one document version, pinned to one workflow definition version. Its state is
 * what {@link com.docflow.workflow.engine.ReviewEngine} returns; this class only stores it.
 */
@Entity
@Table(name = "workflow_instances")
public class WorkflowInstance {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @TenantId
    @Column(name = "tenant_id", nullable = false, updatable = false)
    private String tenantId;

    @Column(name = "document_id", nullable = false, updatable = false)
    private long documentId;

    @Column(name = "version_id", nullable = false, updatable = false)
    private long versionId;

    @Column(name = "definition_id", nullable = false, updatable = false)
    private long definitionId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private Model.ReviewStatus status;

    @Column(name = "current_step", nullable = false)
    private int currentStep;

    @Column(name = "current_step_due_at")
    private Instant currentStepDueAt;

    @Column(name = "current_step_escalated", nullable = false)
    private boolean currentStepEscalated;

    @Column(name = "submitted_by", nullable = false, updatable = false)
    private String submittedBy;

    @Column(name = "submitted_at", nullable = false, updatable = false)
    private Instant submittedAt;

    @Column(name = "submit_comment", updatable = false)
    private String submitComment;

    @Column(name = "finished_at")
    private Instant finishedAt;

    @Column(name = "decided_by")
    private String decidedBy;

    @Column(name = "outcome_comment")
    private String outcomeComment;

    /** Optimistic locking, on top of the row lock every decision takes. */
    @Version
    private long version;

    protected WorkflowInstance() {} // for JPA

    static WorkflowInstance start(long documentId, long versionId, long definitionId, Actor actor, String comment, Instant now) {
        WorkflowInstance instance = new WorkflowInstance();
        instance.documentId = documentId;
        instance.versionId = versionId;
        instance.definitionId = definitionId;
        instance.status = Model.ReviewStatus.IN_PROGRESS;
        instance.submittedBy = actor.username();
        instance.submittedAt = now;
        instance.submitComment = comment;
        return instance;
    }

    /** Stores the engine's new state (and, once finished, who decided and why). */
    void update(Model.Review review, String decider, String comment, Instant now) {
        this.status = review.status();
        this.currentStep = review.currentStep();
        this.currentStepDueAt = review.dueAt();
        this.currentStepEscalated = review.escalated();
        if (review.status().isFinished() && finishedAt == null) {
            this.finishedAt = now;
            this.decidedBy = decider;
            this.outcomeComment = comment;
        }
    }

    public Long getId() {
        return id;
    }

    public long getDocumentId() {
        return documentId;
    }

    public long getVersionId() {
        return versionId;
    }

    public long getDefinitionId() {
        return definitionId;
    }

    public Model.ReviewStatus getStatus() {
        return status;
    }

    public int getCurrentStep() {
        return currentStep;
    }

    public Instant getCurrentStepDueAt() {
        return currentStepDueAt;
    }

    public boolean isCurrentStepEscalated() {
        return currentStepEscalated;
    }

    public String getSubmittedBy() {
        return submittedBy;
    }

    public Instant getSubmittedAt() {
        return submittedAt;
    }

    public String getSubmitComment() {
        return submitComment;
    }

    public Instant getFinishedAt() {
        return finishedAt;
    }

    public String getDecidedBy() {
        return decidedBy;
    }

    public String getOutcomeComment() {
        return outcomeComment;
    }
}
