package com.docflow.workflow.engine;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * The engine's vocabulary: immutable values only. The workflow module maps its JPA entities to
 * these and back.
 */
public final class Model {

    private Model() {}

    /**
     * How a step's approvers decide.
     *
     * <ul>
     *   <li>{@link #ANY}: the first decision decides the step, approve or reject; the other tasks close.</li>
     *   <li>{@link #ALL}: everyone must approve; the first rejection rejects the step.</li>
     *   <li>{@link #QUORUM}: approved once {@code quorum} approvers approved; rejected as soon as so many
     *       rejected that the quorum can no longer be reached.</li>
     * </ul>
     */
    public enum StepMode { ANY, ALL, QUORUM }

    /** Mirrors the CHECK constraint on {@code step_tasks.kind}. */
    public enum TaskKind {
        /** Assigned when the step started. */
        REGULAR,
        /** Handed over by another approver (who then no longer decides). */
        DELEGATED,
        /** Created because the step was overdue; one escalation decision decides the step. */
        ESCALATION
    }

    /** Mirrors the CHECK constraint on {@code step_tasks.status}. */
    public enum TaskStatus {
        PENDING,
        APPROVED,
        REJECTED,
        /** Handed to someone else, who got a DELEGATED task. */
        DELEGATED,
        /** Not decided in time: the step was escalated. */
        EXPIRED,
        /** No longer needed: the step (or the review) was decided without this task. */
        CLOSED;

        public boolean isOpen() {
            return switch (this) {
                case PENDING -> true;
                case APPROVED, REJECTED, DELEGATED, EXPIRED, CLOSED -> false;
            };
        }
    }

    /** Mirrors the CHECK constraint on {@code workflow_instances.status}. */
    public enum ReviewStatus {
        IN_PROGRESS,
        /** Every step approved: the document is published. */
        APPROVED,
        /** A step rejected it: back to the author as a draft. */
        REJECTED,
        /** Withdrawn before a decision: back to a draft. */
        CANCELLED;

        public boolean isFinished() {
            return switch (this) {
                case IN_PROGRESS -> false;
                case APPROVED, REJECTED, CANCELLED -> true;
            };
        }
    }

    /**
     * One step of a (pinned) workflow definition, as far as the engine needs it. Who the approvers
     * are is resolved by the caller (directory lookups are I/O).
     *
     * @param quorum approvals needed in QUORUM mode (ignored otherwise)
     * @param dueIn  how long the step may take before it is escalated; null = no deadline
     */
    public record Step(int number, String name, StepMode mode, int quorum, Duration dueIn) {

        /** The fewest approvers that can ever satisfy the step. */
        public int approversNeeded() {
            return switch (mode) {
                case ANY, ALL -> 1;
                case QUORUM -> quorum;
            };
        }
    }

    /**
     * One person's task in one step.
     *
     * @param id            the database id, or null for a task the engine just created
     * @param delegatedFrom for a DELEGATED task: the id of the task it replaces
     * @param delegatedTo   for a task with status DELEGATED: who took it over
     */
    public record Task(Long id, int step, String assignee, TaskKind kind, TaskStatus status, Long delegatedFrom,
            String delegatedTo, String comment, Instant createdAt, Instant decidedAt) {

        static Task pending(int step, String assignee, TaskKind kind, Long delegatedFrom, Instant now) {
            return new Task(null, step, assignee, kind, TaskStatus.PENDING, delegatedFrom, null, null, now, null);
        }

        Task decided(TaskStatus newStatus, String newComment, Instant now) {
            return new Task(id, step, assignee, kind, newStatus, delegatedFrom, delegatedTo, newComment, createdAt, now);
        }

        Task delegatedTo(String delegate, String newComment, Instant now) {
            return new Task(id, step, assignee, kind, TaskStatus.DELEGATED, delegatedFrom, delegate, newComment, createdAt, now);
        }
    }

    /**
     * A review in progress or finished.
     *
     * @param currentStep the active step's number (0 before the first one is activated)
     * @param dueAt       when the active step becomes overdue; null = no deadline
     * @param escalated   whether the active step has been escalated
     */
    public record Review(ReviewStatus status, int currentStep, Instant dueAt, boolean escalated, List<Task> tasks) {

        public Review {
            tasks = List.copyOf(tasks);
        }

        public List<Task> tasksOf(int step) {
            return tasks.stream().filter(t -> t.step() == step).toList();
        }
    }

    /** The new state plus what the caller must do about it. */
    public record Result(Review review, List<Effect> effects) {

        public Result {
            effects = List.copyOf(effects);
        }
    }
}
