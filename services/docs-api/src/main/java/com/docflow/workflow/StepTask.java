package com.docflow.workflow;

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
import java.util.Objects;
import org.hibernate.annotations.TenantId;

/**
 * One approver's task in one step of a review. Decided exactly once: a database trigger refuses any
 * change to a task that is no longer PENDING.
 */
@Entity
@Table(name = "step_tasks")
public class StepTask {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @TenantId
    @Column(name = "tenant_id", nullable = false, updatable = false)
    private String tenantId;

    @Column(name = "instance_id", nullable = false, updatable = false)
    private long instanceId;

    @Column(name = "step_number", nullable = false, updatable = false)
    private int stepNumber;

    @Column(nullable = false, updatable = false)
    private String assignee;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, updatable = false)
    private Model.TaskKind kind;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private Model.TaskStatus status;

    @Column(name = "delegated_from", updatable = false)
    private Long delegatedFrom;

    @Column(name = "delegated_to")
    private String delegatedTo;

    private String comment;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "decided_at")
    private Instant decidedAt;

    @Version
    private long version;

    protected StepTask() {} // for JPA

    static StepTask from(long instanceId, Model.Task task) {
        StepTask entity = new StepTask();
        entity.instanceId = instanceId;
        entity.stepNumber = task.step();
        entity.assignee = task.assignee();
        entity.kind = task.kind();
        entity.status = task.status();
        entity.delegatedFrom = task.delegatedFrom();
        entity.delegatedTo = task.delegatedTo();
        entity.comment = task.comment();
        entity.createdAt = task.createdAt();
        entity.decidedAt = task.decidedAt();
        return entity;
    }

    Model.Task toModel() {
        return new Model.Task(id, stepNumber, assignee, kind, status, delegatedFrom, delegatedTo, comment, createdAt, decidedAt);
    }

    /** Copies the engine's decision onto this row, if anything changed (so untouched tasks aren't updated). */
    boolean update(Model.Task task) {
        if (status == task.status() && Objects.equals(comment, task.comment()) && Objects.equals(delegatedTo, task.delegatedTo())
                && Objects.equals(decidedAt, task.decidedAt())) {
            return false;
        }
        this.status = task.status();
        this.comment = task.comment();
        this.delegatedTo = task.delegatedTo();
        this.decidedAt = task.decidedAt();
        return true;
    }

    public Long getId() {
        return id;
    }

    public long getInstanceId() {
        return instanceId;
    }

    public int getStepNumber() {
        return stepNumber;
    }

    public String getAssignee() {
        return assignee;
    }

    public Model.TaskKind getKind() {
        return kind;
    }

    public Model.TaskStatus getStatus() {
        return status;
    }
}
