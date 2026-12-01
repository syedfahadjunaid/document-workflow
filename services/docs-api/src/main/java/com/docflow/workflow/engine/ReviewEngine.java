package com.docflow.workflow.engine;

import com.docflow.workflow.engine.Model.Result;
import com.docflow.workflow.engine.Model.Review;
import com.docflow.workflow.engine.Model.ReviewStatus;
import com.docflow.workflow.engine.Model.Step;
import com.docflow.workflow.engine.Model.Task;
import com.docflow.workflow.engine.Model.TaskKind;
import com.docflow.workflow.engine.Model.TaskStatus;
import com.docflow.workflow.engine.WorkflowException.Code;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * The rules of a review, as pure functions over immutable state (see the package description).
 *
 * <p>One engine per pinned workflow definition: it knows the steps; the review state is passed in
 * and a new one comes back with the {@link Effect}s the caller must carry out. A review moves like this:
 *
 * <pre>
 * start()                       -> ActivateStep(1)
 * activate(1, approvers)        -> a PENDING task per approver (never the author or submitter)
 * decide(task, approve/reject)  -> the step is still open, or approved (ActivateStep(next) or
 *                                  ReviewApproved), or rejected (ReviewRejected)
 * delegate(task, to)            -> the task moves to someone else, who decides in its place
 * escalate(approvers)           -> overdue: open tasks expire, escalation approvers decide instead
 * withdraw()                    -> the review ends without a decision
 * </pre>
 */
public final class ReviewEngine {

    private final List<Step> steps;

    /** @param steps the pinned definition's steps, numbered 1, 2, 3... */
    public ReviewEngine(List<Step> steps) {
        if (steps.isEmpty()) {
            throw new IllegalArgumentException("A workflow needs at least one step");
        }
        for (int i = 0; i < steps.size(); i++) {
            if (steps.get(i).number() != i + 1) {
                throw new IllegalArgumentException("Steps must be numbered 1.." + steps.size());
            }
        }
        this.steps = List.copyOf(steps);
    }

    public Step step(int number) {
        if (number < 1 || number > steps.size()) {
            throw new WorkflowException(Code.WRONG_STEP, "There is no step " + number);
        }
        return steps.get(number - 1);
    }

    public int stepCount() {
        return steps.size();
    }

    /** A new review: nothing assigned yet; the caller activates step 1. */
    public Result start() {
        return new Result(new Review(ReviewStatus.IN_PROGRESS, 0, null, false, List.of()), List.of(new Effect.ActivateStep(1)));
    }

    /**
     * Starts the next step with these approvers. People in {@code excluded} (the author and the
     * submitter) never get a task: nobody approves their own document.
     *
     * @param kind REGULAR normally; ESCALATION when the caller had to fall back to escalation approvers
     *             because the step's own approvers can no longer be found (then one decision decides)
     * @throws WorkflowException NOT_ENOUGH_APPROVERS if fewer remain than the step needs
     */
    public Result activate(Review review, int number, Collection<String> candidates, Set<String> excluded, TaskKind kind,
            Instant now) {
        requireInProgress(review);
        if (number != review.currentStep() + 1) {
            throw new WorkflowException(Code.WRONG_STEP, "Step " + number + " can't start after step " + review.currentStep());
        }
        Step step = step(number);
        List<String> approvers = eligible(candidates, excluded);
        int needed = kind == TaskKind.ESCALATION ? 1 : step.approversNeeded();
        if (approvers.size() < needed) {
            throw new WorkflowException(Code.NOT_ENOUGH_APPROVERS, "Step " + number + " (" + step.name() + ") needs "
                    + needed + " approver(s) other than the author and submitter, but " + approvers.size() + " found.");
        }
        List<Task> tasks = new ArrayList<>(review.tasks());
        List<Effect> effects = new ArrayList<>();
        for (String approver : approvers) {
            tasks.add(Task.pending(number, approver, kind, null, now));
            effects.add(new Effect.TaskAssigned(approver, number, kind));
        }
        boolean escalated = kind == TaskKind.ESCALATION;
        Instant dueAt = escalated || step.dueIn() == null ? null : now.plus(step.dueIn());
        return new Result(new Review(ReviewStatus.IN_PROGRESS, number, dueAt, escalated, tasks), effects);
    }

    /**
     * An approver decides their task. A rejection must have a comment (the author needs to know why).
     *
     * @throws WorkflowException NOT_YOUR_TASK, TASK_NOT_PENDING, COMMENT_REQUIRED or REVIEW_FINISHED
     */
    public Result decide(Review review, long taskId, String actor, boolean approve, String comment, Instant now) {
        requireInProgress(review);
        Task task = openTaskOf(review, taskId, actor);
        String note = normalised(comment);
        if (!approve && note == null) {
            throw new WorkflowException(Code.COMMENT_REQUIRED, "Say why you reject it: the author will read your comment.");
        }
        Task decided = task.decided(approve ? TaskStatus.APPROVED : TaskStatus.REJECTED, note, now);
        List<Task> tasks = replace(review.tasks(), decided);
        Step step = step(task.step());

        return switch (outcome(step, tasksOf(tasks, step.number()), decided)) {
            case OPEN -> new Result(withTasks(review, tasks), List.of());
            case APPROVED -> {
                List<Task> closed = closeOpenTasks(tasks, step.number(), now);
                if (step.number() == steps.size()) {
                    yield new Result(new Review(ReviewStatus.APPROVED, step.number(), null, review.escalated(), closed),
                            List.of(new Effect.StepApproved(step.number()), new Effect.ReviewApproved(actor)));
                }
                yield new Result(new Review(ReviewStatus.IN_PROGRESS, step.number(), null, review.escalated(), closed),
                        List.of(new Effect.StepApproved(step.number()), new Effect.ActivateStep(step.number() + 1)));
            }
            case REJECTED -> new Result(
                    new Review(ReviewStatus.REJECTED, step.number(), null, review.escalated(), closeOpenTasks(tasks, step.number(), now)),
                    List.of(new Effect.ReviewRejected(actor, note, step.number())));
        };
    }

    /**
     * An approver hands their task to someone else, who then decides in their place (and counts as
     * them in ALL and QUORUM steps).
     *
     * @param excluded the author and submitter: they can't take over a review of their own document
     * @throws WorkflowException SAME_PERSON, SELF_APPROVAL or ALREADY_APPROVER besides the decide() errors
     */
    public Result delegate(Review review, long taskId, String actor, String delegate, String comment, Set<String> excluded,
            Instant now) {
        requireInProgress(review);
        Task task = openTaskOf(review, taskId, actor);
        String to = Objects.requireNonNull(delegate, "delegate").strip();
        if (to.equals(actor)) {
            throw new WorkflowException(Code.SAME_PERSON, "You can't delegate a task to yourself.");
        }
        if (excluded.contains(to)) {
            throw new WorkflowException(Code.SELF_APPROVAL, to + " wrote or submitted this document and can't review it.");
        }
        boolean alreadyApprover = tasksOf(review.tasks(), task.step()).stream()
                .anyMatch(t -> t.assignee().equals(to) && t.status().isOpen());
        if (alreadyApprover) {
            throw new WorkflowException(Code.ALREADY_APPROVER, to + " already has a task in this step.");
        }
        TaskKind kind = task.kind() == TaskKind.ESCALATION ? TaskKind.ESCALATION : TaskKind.DELEGATED;
        List<Task> tasks = new ArrayList<>(replace(review.tasks(), task.delegatedTo(to, normalised(comment), now)));
        tasks.add(Task.pending(task.step(), to, kind, task.id(), now));
        return new Result(withTasks(review, tasks), List.of(new Effect.TaskAssigned(to, task.step(), kind)));
    }

    /**
     * The active step is overdue: its open tasks expire, and the escalation approvers get a task
     * each. The first escalation decision decides the step, whatever its mode.
     *
     * @throws WorkflowException NOT_OVERDUE if the step has no deadline, isn't late yet, or was already
     *         escalated; NOT_ENOUGH_APPROVERS if nobody (except the author and submitter) is left
     */
    public Result escalate(Review review, Collection<String> candidates, Set<String> excluded, Instant now) {
        requireInProgress(review);
        if (review.dueAt() == null || now.isBefore(review.dueAt()) || review.escalated()) {
            throw new WorkflowException(Code.NOT_OVERDUE, "Step " + review.currentStep() + " isn't overdue.");
        }
        List<String> approvers = eligible(candidates, excluded);
        if (approvers.isEmpty()) {
            throw new WorkflowException(Code.NOT_ENOUGH_APPROVERS, "Nobody to escalate step " + review.currentStep() + " to.");
        }
        int number = review.currentStep();
        List<String> expired = new ArrayList<>();
        List<Task> tasks = new ArrayList<>();
        for (Task task : review.tasks()) {
            if (task.step() == number && task.status().isOpen()) {
                expired.add(task.assignee());
                tasks.add(task.decided(TaskStatus.EXPIRED, null, now));
            } else {
                tasks.add(task);
            }
        }
        List<Effect> effects = new ArrayList<>();
        effects.add(new Effect.StepEscalated(number, expired, approvers));
        for (String approver : approvers) {
            tasks.add(Task.pending(number, approver, TaskKind.ESCALATION, null, now));
            effects.add(new Effect.TaskAssigned(approver, number, TaskKind.ESCALATION));
        }
        return new Result(new Review(ReviewStatus.IN_PROGRESS, number, null, true, tasks), effects);
    }

    /** Ends the review without a decision: every open task closes. Who may withdraw is the caller's rule. */
    public Result withdraw(Review review, String actor, Instant now) {
        requireInProgress(review);
        List<Task> tasks = review.tasks().stream()
                .map(t -> t.status().isOpen() ? t.decided(TaskStatus.CLOSED, null, now) : t)
                .toList();
        return new Result(new Review(ReviewStatus.CANCELLED, review.currentStep(), null, review.escalated(), tasks),
                List.of(new Effect.ReviewWithdrawn(actor)));
    }

    // ---- rules ------------------------------------------------------------------------------------

    private enum StepOutcome { OPEN, APPROVED, REJECTED }

    /** Whether the step is decided after {@code decided}, given all of the step's tasks. */
    private static StepOutcome outcome(Step step, List<Task> stepTasks, Task decided) {
        StepOutcome thisDecision = decided.status() == TaskStatus.APPROVED ? StepOutcome.APPROVED : StepOutcome.REJECTED;
        if (decided.kind() == TaskKind.ESCALATION) {
            return thisDecision; // escalation: the first decision decides
        }
        // The "seats" of the step: each approver once (a delegated task's seat moved to its delegate).
        List<Task> seats = stepTasks.stream()
                .filter(t -> t.kind() != TaskKind.ESCALATION && t.status() != TaskStatus.DELEGATED)
                .toList();
        long approvals = seats.stream().filter(t -> t.status() == TaskStatus.APPROVED).count();
        long rejections = seats.stream().filter(t -> t.status() == TaskStatus.REJECTED).count();
        return switch (step.mode()) {
            case ANY -> thisDecision;
            case ALL -> rejections > 0 ? StepOutcome.REJECTED
                    : approvals == seats.size() ? StepOutcome.APPROVED : StepOutcome.OPEN;
            case QUORUM -> approvals >= step.quorum() ? StepOutcome.APPROVED
                    : seats.size() - rejections < step.quorum() ? StepOutcome.REJECTED : StepOutcome.OPEN;
        };
    }

    private static void requireInProgress(Review review) {
        if (review.status().isFinished()) {
            throw new WorkflowException(Code.REVIEW_FINISHED, "This review is already " + review.status().name().toLowerCase(
                    Locale.ROOT).replace('_', ' ') + ".");
        }
    }

    /** The actor's own task, still open. Someone else's task is reported as not theirs (no details). */
    private static Task openTaskOf(Review review, long taskId, String actor) {
        Task task = review.tasks().stream()
                .filter(t -> t.id() != null && t.id() == taskId && t.assignee().equals(actor))
                .findFirst()
                .orElseThrow(() -> new WorkflowException(Code.NOT_YOUR_TASK, "Task " + taskId + " isn't yours."));
        if (!task.status().isOpen()) {
            throw new WorkflowException(Code.TASK_NOT_PENDING, "This task is already " + task.status().name().toLowerCase(
                    Locale.ROOT) + ".");
        }
        return task;
    }

    private static List<String> eligible(Collection<String> candidates, Set<String> excluded) {
        Set<String> unique = new LinkedHashSet<>();
        for (String candidate : candidates) {
            if (candidate != null && !candidate.isBlank() && !excluded.contains(candidate)) {
                unique.add(candidate);
            }
        }
        return List.copyOf(unique);
    }

    private static List<Task> closeOpenTasks(List<Task> tasks, int step, Instant now) {
        return tasks.stream()
                .map(t -> t.step() == step && t.status().isOpen() ? t.decided(TaskStatus.CLOSED, null, now) : t)
                .toList();
    }

    private static List<Task> replace(List<Task> tasks, Task changed) {
        return tasks.stream().map(t -> t.id() != null && t.id().equals(changed.id()) ? changed : t).toList();
    }

    private static List<Task> tasksOf(List<Task> tasks, int step) {
        return tasks.stream().filter(t -> t.step() == step).toList();
    }

    private static Review withTasks(Review review, List<Task> tasks) {
        return new Review(review.status(), review.currentStep(), review.dueAt(), review.escalated(), tasks);
    }

    private static String normalised(String comment) {
        return comment == null || comment.isBlank() ? null : comment.strip();
    }
}
