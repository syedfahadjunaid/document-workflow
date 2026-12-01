package com.docflow.workflow.engine;

import java.util.List;

/**
 * Something the caller has to do because of a transition: the engine decides, the caller acts
 * (resolve approvers, notify, publish the document, write the audit trail).
 */
public sealed interface Effect {

    /** Start this step: look up its approvers and call {@link ReviewEngine#activate}. */
    record ActivateStep(int step) implements Effect {}

    /** Someone has a new task (notify them). */
    record TaskAssigned(String assignee, int step, Model.TaskKind kind) implements Effect {}

    /** A step was approved (the next one starts, or the review is approved). */
    record StepApproved(int step) implements Effect {}

    /** A step was overdue: these tasks expired and these people decide instead. */
    record StepEscalated(int step, List<String> expired, List<String> escalatedTo) implements Effect {

        public StepEscalated {
            expired = List.copyOf(expired);
            escalatedTo = List.copyOf(escalatedTo);
        }
    }

    /** Every step approved: publish the reviewed version. */
    record ReviewApproved(String decidedBy) implements Effect {}

    /** Rejected in {@code step}: the document goes back to its author. */
    record ReviewRejected(String decidedBy, String comment, int step) implements Effect {}

    /** Withdrawn before a decision: the document goes back to a draft. */
    record ReviewWithdrawn(String by) implements Effect {}
}
