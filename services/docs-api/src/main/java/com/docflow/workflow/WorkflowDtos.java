package com.docflow.workflow;

import com.docflow.workflow.engine.Model;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;

/** Request and response shapes of the workflow API. */
final class WorkflowDtos {

    private WorkflowDtos() {}

    // ---- definitions --------------------------------------------------------------------------------

    /**
     * @param dueIn      ISO-8601 duration, e.g. "PT48H" (whole minutes, 1 minute to 30 days); null = no deadline
     * @param escalateTo who decides when the step is overdue; null = the owner's manager (else the admins)
     */
    record StepInput(
            @NotBlank @Size(max = 80) String name,
            @NotNull @Valid ApproverRule approvers,
            @NotNull Model.StepMode mode,
            Integer quorum,
            @Size(max = 20) String dueIn,
            @Valid ApproverRule escalateTo) {}

    record CreateDefinition(
            @NotBlank @Pattern(regexp = "^[a-z][a-z0-9-]{1,49}$", message = "lowercase letters, digits and dashes") String key,
            @NotBlank @Size(max = 120) String name,
            @NotNull @Size(min = 1, max = 20) List<@Valid @NotNull StepInput> steps) {}

    /** A new version of an existing workflow; {@code basedOnVersion} is the version the editor saw. */
    record NewVersion(
            @NotNull Integer basedOnVersion,
            @NotBlank @Size(max = 120) String name,
            @NotNull @Size(min = 1, max = 20) List<@Valid @NotNull StepInput> steps) {}

    record StepView(int number, String name, ApproverRule approvers, Model.StepMode mode, Integer quorum, String dueIn,
            ApproverRule escalateTo) {}

    record DefinitionView(long id, String key, int version, String name, String createdBy, Instant createdAt,
            List<StepView> steps) {}

    // ---- reviews --------------------------------------------------------------------------------------

    /** @param documentVersion the document's {@code version} (optimistic locking) the submitter saw */
    record SubmitReview(
            @NotBlank String workflowKey,
            @NotNull Long documentVersion,
            @Size(max = 2000) String comment) {}

    record Decision(@Size(max = 2000) String comment) {}

    record Delegation(@NotBlank @Size(max = 100) String to, @Size(max = 2000) String comment) {}

    record TaskView(long id, String assignee, Model.TaskKind kind, Model.TaskStatus status, String delegatedTo,
            Long delegatedFrom, String comment, Instant createdAt, Instant decidedAt) {}

    /**
     * @param state WAITING (not started), ACTIVE, APPROVED, REJECTED, or SKIPPED (the review ended first)
     */
    record ReviewStepView(int number, String name, ApproverRule approvers, Model.StepMode mode, Integer quorum, String dueIn,
            String state, Instant dueAt, boolean escalated, List<TaskView> tasks) {}

    /**
     * @param myTaskId    the caller's open task in this review, if any (they may approve, reject, delegate)
     * @param canWithdraw whether the caller may withdraw it
     */
    record ReviewView(long id, long documentId, int versionNumber, String workflowKey, int workflowVersion,
            String workflowName, Model.ReviewStatus status, int currentStep, String submittedBy, Instant submittedAt,
            String submitComment, Instant finishedAt, String decidedBy, String outcomeComment, List<ReviewStepView> steps,
            Long myTaskId, boolean canWithdraw) {}

    record WorkflowChoice(String key, int version, String name) {}

    /**
     * Everything the document page needs about reviews.
     *
     * @param canSubmit whether the caller may submit the document now (EDIT, and its status allows it)
     * @param workflows the workflows to choose from when submitting (only when {@code canSubmit})
     * @param current   the review in progress, or null
     */
    record DocumentReviews(boolean canSubmit, List<WorkflowChoice> workflows, ReviewView current, List<ReviewView> past) {}

    /** One open task in the caller's inbox. */
    record MyTask(long taskId, long reviewId, long documentId, String documentTitle, int versionNumber, String stepName,
            Model.TaskKind kind, Instant assignedAt, Instant dueAt) {}
}
