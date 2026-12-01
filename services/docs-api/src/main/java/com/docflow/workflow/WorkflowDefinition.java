package com.docflow.workflow;

import com.docflow.workflow.engine.Model;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * One version of a workflow definition. Immutable, like its database rows: a change is a new version
 * with the same key, and reviews stay pinned to the version they started with.
 */
public record WorkflowDefinition(long id, String key, int version, String name, String createdBy, Instant createdAt,
        List<Step> steps) {

    public WorkflowDefinition {
        steps = List.copyOf(steps);
    }

    /**
     * @param quorum     approvals needed in QUORUM mode, else null
     * @param dueIn      how long the step may take before it is escalated, or null
     * @param escalateTo who decides an overdue step; null = the owner's manager (falling back to the admins)
     */
    public record Step(int number, String name, ApproverRule approvers, Model.StepMode mode, Integer quorum, Duration dueIn,
            ApproverRule escalateTo) {

        Model.Step toEngine() {
            return new Model.Step(number, name, mode, quorum == null ? 0 : quorum, dueIn);
        }
    }

    public Step step(int number) {
        return steps.get(number - 1);
    }

    List<Model.Step> engineSteps() {
        return steps.stream().map(Step::toEngine).toList();
    }
}
