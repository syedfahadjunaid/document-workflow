package com.docflow.workflow.engine;

/**
 * A rule of the review engine says no. The {@code code} is machine-readable; the workflow module
 * maps it to an HTTP status (see {@code ReviewService}).
 */
public class WorkflowException extends RuntimeException {

    /** Every way the engine can refuse. */
    public enum Code {
        /** The review is already approved, rejected or withdrawn. */
        REVIEW_FINISHED,
        /** No such task in this review, or it belongs to someone else. */
        NOT_YOUR_TASK,
        /** The task was already decided, delegated, closed or expired. */
        TASK_NOT_PENDING,
        /** A rejection must say why. */
        COMMENT_REQUIRED,
        /** The author or submitter can't approve (or be delegated) their own document. */
        SELF_APPROVAL,
        /** The delegate already has a pending task in this step. */
        ALREADY_APPROVER,
        /** Delegating a task to oneself. */
        SAME_PERSON,
        /** Fewer approvers than the step needs. */
        NOT_ENOUGH_APPROVERS,
        /** Escalating a step that isn't overdue (or was already escalated). */
        NOT_OVERDUE,
        /** A step activated out of order. */
        WRONG_STEP
    }

    private final Code code;

    public WorkflowException(Code code, String message) {
        super(message);
        this.code = code;
    }

    public Code code() {
        return code;
    }
}
