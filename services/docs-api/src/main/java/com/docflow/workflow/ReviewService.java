package com.docflow.workflow;

import com.docflow.audit.AuditEntity;
import com.docflow.audit.AuditTrail;
import com.docflow.documents.Document;
import com.docflow.documents.DocumentAction;
import com.docflow.documents.DocumentService;
import com.docflow.folders.Permission;
import com.docflow.shared.Actor;
import com.docflow.shared.Errors;
import com.docflow.signatures.SignatureDtos;
import com.docflow.signatures.Signatures;
import com.docflow.workflow.WorkflowDtos.DocumentReviews;
import com.docflow.workflow.WorkflowDtos.MyTask;
import com.docflow.workflow.WorkflowDtos.ReviewStepView;
import com.docflow.workflow.WorkflowDtos.ReviewView;
import com.docflow.workflow.WorkflowDtos.TaskView;
import com.docflow.workflow.WorkflowDtos.WorkflowChoice;
import com.docflow.workflow.engine.Effect;
import com.docflow.workflow.engine.Model;
import com.docflow.workflow.engine.ReviewEngine;
import com.docflow.workflow.engine.WorkflowException;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Runs reviews: submit, approve, reject, delegate, withdraw, escalate. The rules are in the pure
 * {@link ReviewEngine}; this service does everything around them:
 *
 * <ol>
 *   <li>lock the review row ({@code SELECT ... FOR UPDATE}): decisions on one review take turns;</li>
 *   <li>read its state, the pinned definition version and the document;</li>
 *   <li>ask the engine, which returns the new state and {@link Effect}s;</li>
 *   <li>carry out the effects: look up approvers for a step that starts (user directory), store the
 *       new state, publish or send back the document, write the audit trail, and publish events for
 *       notifications (stored in the outbox in this same transaction).</li>
 * </ol>
 *
 * <p>Nobody approves their own document: the document's owner and the review's submitter never get a
 * task, and can't be delegated one.
 *
 * <p>Every approval and rejection is signed ({@link Signatures}) in the same transaction: a decision
 * can't be committed without its signature.
 */
@Service
@Transactional(readOnly = true)
public class ReviewService {

    private final WorkflowInstanceRepository instances;
    private final StepTaskRepository tasks;
    private final WorkflowDefinitions definitions;
    private final ApproverResolver approvers;
    private final DocumentService documents;
    private final AuditTrail audit;
    private final ApplicationEventPublisher events;
    private final Signatures signatures;
    private final JdbcClient jdbc;
    private final Clock clock;

    ReviewService(WorkflowInstanceRepository instances, StepTaskRepository tasks, WorkflowDefinitions definitions,
            ApproverResolver approvers, DocumentService documents, AuditTrail audit, ApplicationEventPublisher events,
            Signatures signatures, JdbcClient jdbc, Clock clock) {
        this.instances = instances;
        this.tasks = tasks;
        this.definitions = definitions;
        this.approvers = approvers;
        this.documents = documents;
        this.audit = audit;
        this.events = events;
        this.signatures = signatures;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /** One operation on one review: everything the steps above need, in one place. */
    private static final class Run {
        final Actor actor;
        final WorkflowInstance instance;
        final WorkflowDefinition definition;
        final ReviewEngine engine;
        final Document document;
        final Set<String> excluded;
        final Instant now;
        final Map<Long, StepTask> taskRows = new HashMap<>();
        int versionNumber;
        final List<StepTask> newTaskRows = new ArrayList<>();
        Model.Review review;

        Run(Actor actor, WorkflowInstance instance, WorkflowDefinition definition, Document document, Instant now) {
            this.actor = actor;
            this.instance = instance;
            this.definition = definition;
            this.engine = new ReviewEngine(definition.engineSteps());
            this.document = document;
            this.excluded = Set.copyOf(List.of(document.getOwner(), instance.getSubmittedBy())); // may be one person
            this.now = now;
        }
    }

    // ---- submit -----------------------------------------------------------------------------------

    /**
     * Sends the document's current version for review with the latest version of a workflow
     * (EDIT on the folder). Every step must have enough approvers right now (other than the author
     * and the submitter), or nothing starts (422 {@code not_enough_approvers}).
     */
    @Transactional
    public ReviewView submit(Actor actor, long documentId, WorkflowDtos.SubmitReview request) {
        Instant now = clock.instant();
        Document document = documents.lockForSubmission(actor, documentId, request.documentVersion());
        WorkflowDefinition definition = definitions.latest(actor.tenantId(), request.workflowKey())
                .orElseThrow(() -> Errors.BusinessRuleException.forField("unknown_workflow", "workflowKey",
                        "There is no workflow \"" + request.workflowKey() + "\"."));
        Set<String> excluded = Set.copyOf(List.of(document.getOwner(), actor.username())); // may be one person
        for (WorkflowDefinition.Step step : definition.steps()) {
            long eligible = approvers.resolve(actor.tenantId(), step.approvers(), document.getOwner()).stream()
                    .filter(person -> !excluded.contains(person)).count();
            int needed = step.toEngine().approversNeeded();
            if (eligible < needed) {
                throw Errors.BusinessRuleException.forField("not_enough_approvers", "workflowKey", "Step " + step.number()
                        + " (" + step.name() + ") needs " + needed + " approver(s) from " + step.approvers()
                        + " other than the author and submitter, but there " + (eligible == 1 ? "is " : "are ") + eligible + ".");
            }
        }

        WorkflowInstance instance = instances.saveAndFlush(WorkflowInstance.start(document.getId(),
                document.getCurrentVersionId(), definition.id(), actor, normalised(request.comment()), now));
        documents.reviewStarted(document, actor);
        Run run = new Run(actor, instance, definition, document, now);
        audit.record(actor, "REVIEW_SUBMITTED", AuditEntity.REVIEW, instance.getId(), document.getId(), details(
                "workflow", definition.key(), "workflowVersion", definition.version(),
                "versionNumber", documents.versionNumber(instance.getVersionId()), "comment", instance.getSubmitComment()));
        Model.Result started = run.engine.start();
        run.review = started.review();
        drive(run, started.effects());
        return view(actor, instance, definition, document);
    }

    // ---- decide, delegate, withdraw -----------------------------------------------------------------

    /**
     * The assignee approves or rejects their task (a rejection needs a comment). The decision is
     * signed: the exact file (its SHA-256), the step, the decision, who and when, chained to the
     * tenant's previous signature. Signing comes last, so the chain's lock is held only until commit.
     */
    @Transactional
    public ReviewView decide(Actor actor, long taskId, boolean approve, String comment) {
        Run run = load(actor, instanceOfMyTask(actor, taskId));
        Model.Task task = taskOf(run, taskId);
        Model.Result result = run.engine.decide(run.review, taskId, actor.username(), approve, comment, run.now);
        audit.record(actor, approve ? "TASK_APPROVED" : "TASK_REJECTED", AuditEntity.REVIEW, run.instance.getId(),
                run.document.getId(), details("taskId", taskId, "step", task.step(), "comment", normalised(comment)));
        run.review = result.review();
        drive(run, result.effects());
        DocumentService.VersionFile file = documents.versionFile(run.instance.getVersionId());
        signatures.sign(new SignatureDtos.Decision(actor.tenantId(), run.document.getId(), file.number(), file.sha256(),
                run.instance.getId(), taskId, task.step(), approve, actor.username(), run.now, normalised(comment)));
        return view(actor, run.instance, run.definition, run.document);
    }

    /** The assignee hands their task to someone else in the company, who then decides in their place. */
    @Transactional
    public ReviewView delegate(Actor actor, long taskId, WorkflowDtos.Delegation request) {
        Run run = load(actor, instanceOfMyTask(actor, taskId));
        Model.Task task = taskOf(run, taskId);
        String to = request.to().strip();
        Model.Result result = run.engine.delegate(run.review, taskId, actor.username(), to, request.comment(), run.excluded, run.now);
        if (!approvers.exists(actor.tenantId(), to)) {
            throw Errors.BusinessRuleException.forField("unknown_user", "to", "There is no user \"" + to + "\" in your company.");
        }
        audit.record(actor, "TASK_DELEGATED", AuditEntity.REVIEW, run.instance.getId(), run.document.getId(),
                details("taskId", taskId, "step", task.step(), "to", to, "comment", normalised(request.comment())));
        run.review = result.review();
        drive(run, result.effects());
        return view(actor, run.instance, run.definition, run.document);
    }

    /**
     * Ends a review without a decision; the document goes back to a draft. Allowed for the submitter,
     * the document's owner, and anyone with MANAGE on its folder.
     */
    @Transactional
    public ReviewView withdraw(Actor actor, long reviewId) {
        Run run = load(actor, reviewId);
        documents.visible(actor, run.document.getId()); // 404 if they can't see the document
        if (!mayWithdraw(actor, run.instance, run.document)) {
            throw new Errors.ForbiddenException("not_allowed",
                    "Only the submitter, the document's owner or a manager of its folder can withdraw a review.");
        }
        Model.Result result = run.engine.withdraw(run.review, actor.username(), run.now);
        run.review = result.review();
        drive(run, result.effects());
        return view(actor, run.instance, run.definition, run.document);
    }

    // ---- escalation (the background job) --------------------------------------------------------------

    /**
     * Escalates one overdue step of this tenant, if there is one. {@code FOR UPDATE SKIP LOCKED}
     * picks a review nobody else is working on, so several API instances can run the job at once.
     *
     * @return whether a step was escalated (call again until false)
     */
    @Transactional
    public boolean escalateNextOverdue(String tenantId) {
        Instant now = clock.instant();
        Optional<Long> overdue = jdbc.sql("""
                SELECT id FROM workflow_instances
                WHERE tenant_id = :tenant AND status = 'IN_PROGRESS' AND NOT current_step_escalated
                  AND current_step_due_at <= :now
                ORDER BY current_step_due_at
                LIMIT 1
                FOR UPDATE SKIP LOCKED
                """)
                .param("tenant", tenantId)
                .param("now", OffsetDateTime.ofInstant(now, ZoneOffset.UTC))
                .query(Long.class)
                .optional();
        if (overdue.isEmpty()) {
            return false;
        }
        Run run = load(Actor.system(tenantId), overdue.get());
        WorkflowDefinition.Step step = run.definition.step(run.review.currentStep());
        List<String> people = approvers.escalation(tenantId, step, run.document.getOwner(), run.excluded);
        Model.Result result;
        try {
            result = run.engine.escalate(run.review, people, run.excluded, run.now);
        } catch (WorkflowException e) {
            if (e.code() != WorkflowException.Code.NOT_ENOUGH_APPROVERS) {
                throw e;
            }
            // Nobody to escalate to: record it and stop picking this step up; its approvers can still decide.
            Model.Review r = run.review;
            run.instance.update(new Model.Review(r.status(), r.currentStep(), r.dueAt(), true, r.tasks()), null, null, run.now);
            audit.record(run.actor, "STEP_ESCALATION_FAILED", AuditEntity.REVIEW, run.instance.getId(), run.document.getId(),
                    details("step", r.currentStep(), "reason", e.getMessage()));
            return true;
        }
        run.review = result.review();
        drive(run, result.effects());
        return true;
    }

    // ---- reading --------------------------------------------------------------------------------------

    /** Reviews of a document (VIEW, or reviewer), whether the caller may submit it, and with which workflows. */
    public DocumentReviews reviewsOf(Actor actor, long documentId) {
        Document document = documents.visible(actor, documentId);
        Permission permission = documents.permissionFor(actor, document).orElseThrow();
        boolean canSubmit = permission.includes(Permission.EDIT) && document.getStatus().allows(DocumentAction.SUBMIT);
        List<WorkflowChoice> workflows = canSubmit
                ? definitions.allLatest(actor.tenantId()).stream().map(d -> new WorkflowChoice(d.key(), d.version(), d.name())).toList()
                : List.of();
        ReviewView current = null;
        List<ReviewView> past = new ArrayList<>();
        for (WorkflowInstance instance : instances.findByDocumentIdOrderByIdDesc(documentId)) {
            WorkflowDefinition definition = definitions.byId(actor.tenantId(), instance.getDefinitionId()).orElseThrow();
            ReviewView view = view(actor, instance, definition, document);
            if (instance.getStatus() == Model.ReviewStatus.IN_PROGRESS) {
                current = view;
            } else {
                past.add(view);
            }
        }
        return new DocumentReviews(canSubmit, workflows, current, past);
    }

    /**
     * One review as the caller sees it (VIEW on the document, or a reviewer of it), for the signature
     * list and the certificate.
     */
    ReviewView reviewFor(Actor actor, WorkflowInstance instance, Document document) {
        WorkflowDefinition definition = definitions.byId(actor.tenantId(), instance.getDefinitionId()).orElseThrow();
        return view(actor, instance, definition, document);
    }

    /** The caller's open tasks, oldest first. */
    public List<MyTask> myTasks(Actor actor) {
        return jdbc.sql("""
                SELECT t.id, t.instance_id, t.kind, t.created_at, i.document_id, i.current_step_due_at,
                       d.title, v.number AS version_number, s.name AS step_name
                FROM step_tasks t
                JOIN workflow_instances i ON i.tenant_id = t.tenant_id AND i.id = t.instance_id
                JOIN documents d ON d.tenant_id = i.tenant_id AND d.id = i.document_id
                JOIN document_versions v ON v.tenant_id = i.tenant_id AND v.id = i.version_id
                JOIN workflow_steps s ON s.tenant_id = i.tenant_id AND s.definition_id = i.definition_id
                                     AND s.number = t.step_number
                WHERE t.tenant_id = :tenant AND t.assignee = :me AND t.status = 'PENDING'
                ORDER BY t.created_at, t.id
                """)
                .param("tenant", actor.tenantId())
                .param("me", actor.username())
                .query((rs, row) -> new MyTask(rs.getLong("id"), rs.getLong("instance_id"), rs.getLong("document_id"),
                        rs.getString("title"), rs.getInt("version_number"), rs.getString("step_name"),
                        Model.TaskKind.valueOf(rs.getString("kind")), rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                        Optional.ofNullable(rs.getObject("current_step_due_at", OffsetDateTime.class))
                                .map(OffsetDateTime::toInstant).orElse(null)))
                .list();
    }

    // ---- the engine loop --------------------------------------------------------------------------------

    /** Locks the review, then reads its tasks, its pinned definition and its document. */
    private Run load(Actor actor, long instanceId) {
        WorkflowInstance instance = instances.findForUpdate(instanceId)
                .orElseThrow(() -> new Errors.NotFoundException("Review", instanceId));
        WorkflowDefinition definition = definitions.byId(actor.tenantId(), instance.getDefinitionId())
                .orElseThrow(() -> new IllegalStateException("Review " + instanceId + " lost its definition"));
        Run run = new Run(actor, instance, definition, documents.reviewedDocument(instance.getDocumentId()), clock.instant());
        List<Model.Task> current = new ArrayList<>();
        for (StepTask row : tasks.findByInstanceIdOrderByIdAsc(instanceId)) {
            run.taskRows.put(row.getId(), row);
            current.add(row.toModel());
        }
        run.review = new Model.Review(instance.getStatus(), instance.getCurrentStep(), instance.getCurrentStepDueAt(),
                instance.isCurrentStepEscalated(), current);
        return run;
    }

    /**
     * Applies the engine's effects until none is left: activating a step needs its approvers (I/O),
     * and an activation may itself produce effects. Then stores the state and acts on the rest.
     */
    private void drive(Run run, List<Effect> initial) {
        run.versionNumber = documents.versionNumber(run.instance.getVersionId());
        Deque<Effect> queue = new ArrayDeque<>(initial);
        List<Effect> outcome = new ArrayList<>();
        while (!queue.isEmpty()) {
            Effect effect = queue.removeFirst();
            if (effect instanceof Effect.ActivateStep(int number)) {
                Model.Result activated = activate(run, number);
                run.review = activated.review();
                queue.addAll(activated.effects());
            } else {
                outcome.add(effect);
            }
        }

        String decider = null;
        String comment = null;
        for (Effect effect : outcome) {
            switch (effect) {
                case Effect.ReviewApproved approved -> decider = approved.decidedBy();
                case Effect.ReviewRejected rejected -> {
                    decider = rejected.decidedBy();
                    comment = rejected.comment();
                }
                case Effect.ReviewWithdrawn withdrawn -> decider = withdrawn.by();
                default -> { }
            }
        }
        run.instance.update(run.review, decider, comment, run.now);
        instances.flush(); // the optimistic version check, on top of the row lock
        storeTasks(run);
        for (Effect effect : outcome) {
            carryOut(run, effect);
        }
    }

    /**
     * Starts a step with its approvers. If too few can be found now (people left the group since
     * the review was submitted), the step goes to its escalation approvers instead of getting stuck.
     */
    private Model.Result activate(Run run, int number) {
        WorkflowDefinition.Step step = run.definition.step(number);
        String tenant = run.actor.tenantId();
        List<String> people = approvers.resolve(tenant, step.approvers(), run.document.getOwner());
        try {
            return run.engine.activate(run.review, number, people, run.excluded, Model.TaskKind.REGULAR, run.now);
        } catch (WorkflowException e) {
            if (e.code() != WorkflowException.Code.NOT_ENOUGH_APPROVERS) {
                throw e;
            }
            List<String> fallback = approvers.escalation(tenant, step, run.document.getOwner(), run.excluded);
            audit.record(run.actor, "STEP_REASSIGNED", AuditEntity.REVIEW, run.instance.getId(), run.document.getId(),
                    details("step", number, "reason", e.getMessage(), "to", fallback));
            return run.engine.activate(run.review, number, fallback, run.excluded, Model.TaskKind.ESCALATION, run.now);
        }
    }

    /** Writes changed tasks first, then new ones (a person's old task must be closed before their new one exists). */
    private void storeTasks(Run run) {
        List<Model.Task> created = new ArrayList<>();
        for (Model.Task task : run.review.tasks()) {
            if (task.id() == null) {
                created.add(task);
            } else {
                run.taskRows.get(task.id()).update(task);
            }
        }
        tasks.flush();
        for (Model.Task task : created) {
            StepTask row = tasks.save(StepTask.from(run.instance.getId(), task));
            run.taskRows.put(row.getId(), row);
            run.newTaskRows.add(row);
        }
        tasks.flush();
    }

    private void carryOut(Run run, Effect effect) {
        long reviewId = run.instance.getId();
        long documentId = run.document.getId();
        int versionNumber = run.versionNumber;
        switch (effect) {
            case Effect.TaskAssigned assigned -> {
                StepTask row = run.newTaskRows.stream()
                        .filter(t -> t.getAssignee().equals(assigned.assignee()) && t.getStepNumber() == assigned.step())
                        .reduce((first, second) -> second)
                        .orElseThrow(() -> new IllegalStateException("No task stored for " + assigned));
                events.publishEvent(new ReviewEvents.TaskAssigned(run.actor.tenantId(), reviewId, row.getId(), documentId,
                        run.document.getTitle(), versionNumber, run.definition.step(assigned.step()).name(), assigned.assignee(),
                        assigned.kind().name(), run.review.dueAt()));
            }
            case Effect.StepApproved approved -> audit.record(run.actor, "STEP_APPROVED", AuditEntity.REVIEW, reviewId, documentId,
                    details("step", approved.step(), "name", run.definition.step(approved.step()).name()));
            case Effect.StepEscalated escalated -> audit.record(run.actor, "STEP_ESCALATED", AuditEntity.REVIEW, reviewId,
                    documentId, details("step", escalated.step(), "expired", escalated.expired(), "escalatedTo", escalated.escalatedTo()));
            case Effect.ReviewApproved approved -> {
                documents.reviewApproved(documents.lockForReview(documentId), run.instance.getVersionId(), run.actor);
                audit.record(run.actor, "REVIEW_APPROVED", AuditEntity.REVIEW, reviewId, documentId,
                        details("versionNumber", versionNumber, "published", true));
                finished(run, "APPROVED", approved.decidedBy(), null, versionNumber);
            }
            case Effect.ReviewRejected rejected -> {
                documents.reviewEnded(documents.lockForReview(documentId), run.actor);
                audit.record(run.actor, "REVIEW_REJECTED", AuditEntity.REVIEW, reviewId, documentId,
                        details("step", rejected.step(), "comment", rejected.comment()));
                finished(run, "REJECTED", rejected.decidedBy(), rejected.comment(), versionNumber);
            }
            case Effect.ReviewWithdrawn withdrawn -> {
                documents.reviewEnded(documents.lockForReview(documentId), run.actor);
                audit.record(run.actor, "REVIEW_WITHDRAWN", AuditEntity.REVIEW, reviewId, documentId, Map.of());
                finished(run, "CANCELLED", withdrawn.by(), null, versionNumber);
            }
            case Effect.ActivateStep activate -> throw new IllegalStateException("Unhandled " + activate);
        }
    }

    private void finished(Run run, String outcome, String decidedBy, String comment, int versionNumber) {
        events.publishEvent(new ReviewEvents.ReviewFinished(run.actor.tenantId(), run.instance.getId(), run.document.getId(),
                run.document.getTitle(), versionNumber, outcome, decidedBy, comment, run.document.getOwner(),
                run.instance.getSubmittedBy()));
    }

    // ---- views ------------------------------------------------------------------------------------------

    private ReviewView view(Actor actor, WorkflowInstance instance, WorkflowDefinition definition, Document document) {
        List<StepTask> rows = tasks.findByInstanceIdOrderByIdAsc(instance.getId());
        Long myTask = rows.stream()
                .filter(t -> t.getAssignee().equals(actor.username()) && t.getStatus() == Model.TaskStatus.PENDING)
                .map(StepTask::getId).findFirst().orElse(null);
        List<ReviewStepView> steps = definition.steps().stream().map(step -> {
            boolean active = step.number() == instance.getCurrentStep() && instance.getStatus() == Model.ReviewStatus.IN_PROGRESS;
            List<TaskView> stepTasks = rows.stream().filter(t -> t.getStepNumber() == step.number())
                    .map(t -> {
                        Model.Task m = t.toModel();
                        return new TaskView(t.getId(), m.assignee(), m.kind(), m.status(), m.delegatedTo(), m.delegatedFrom(),
                                m.comment(), m.createdAt(), m.decidedAt());
                    }).toList();
            return new ReviewStepView(step.number(), step.name(), step.approvers(), step.mode(), step.quorum(),
                    step.dueIn() == null ? null : step.dueIn().toString(), stepState(step.number(), instance),
                    active ? instance.getCurrentStepDueAt() : null, active && instance.isCurrentStepEscalated(), stepTasks);
        }).toList();
        boolean canWithdraw = instance.getStatus() == Model.ReviewStatus.IN_PROGRESS && mayWithdraw(actor, instance, document);
        return new ReviewView(instance.getId(), instance.getDocumentId(), documents.versionNumber(instance.getVersionId()),
                definition.key(), definition.version(), definition.name(), instance.getStatus(), instance.getCurrentStep(),
                instance.getSubmittedBy(), instance.getSubmittedAt(), instance.getSubmitComment(), instance.getFinishedAt(),
                instance.getDecidedBy(), instance.getOutcomeComment(), steps, myTask, canWithdraw);
    }

    private static String stepState(int number, WorkflowInstance instance) {
        int current = instance.getCurrentStep();
        if (number < current) {
            return "APPROVED";
        }
        if (number > current) {
            return instance.getStatus() == Model.ReviewStatus.IN_PROGRESS ? "WAITING" : "SKIPPED";
        }
        return switch (instance.getStatus()) {
            case IN_PROGRESS -> "ACTIVE";
            case APPROVED -> "APPROVED";
            case REJECTED -> "REJECTED";
            case CANCELLED -> "SKIPPED";
        };
    }

    private boolean mayWithdraw(Actor actor, WorkflowInstance instance, Document document) {
        return actor.username().equals(instance.getSubmittedBy()) || actor.username().equals(document.getOwner())
                || documents.permissionFor(actor, document).map(p -> p.includes(Permission.MANAGE)).orElse(false);
    }

    // ---- helpers ----------------------------------------------------------------------------------------

    /** The review of a task assigned to the caller; anyone else's task answers 404. */
    private long instanceOfMyTask(Actor actor, long taskId) {
        return tasks.instanceOfTaskAssignedTo(taskId, actor.username())
                .orElseThrow(() -> new Errors.NotFoundException("Task", taskId));
    }

    private static Model.Task taskOf(Run run, long taskId) {
        return run.review.tasks().stream().filter(t -> Objects.equals(t.id(), taskId)).findFirst()
                .orElseThrow(() -> new Errors.NotFoundException("Task", taskId));
    }

    private static String normalised(String text) {
        return text == null || text.isBlank() ? null : text.strip();
    }

    /** An audit details map that, unlike Map.of, keeps null values out instead of failing on them. */
    private static Map<String, Object> details(Object... keysAndValues) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < keysAndValues.length; i += 2) {
            if (keysAndValues[i + 1] != null) {
                map.put((String) keysAndValues[i], keysAndValues[i + 1]);
            }
        }
        return map;
    }

}
