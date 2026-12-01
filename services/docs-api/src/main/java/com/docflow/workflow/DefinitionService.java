package com.docflow.workflow;

import com.docflow.audit.AuditEntity;
import com.docflow.audit.AuditTrail;
import com.docflow.shared.Actor;
import com.docflow.shared.Errors;
import com.docflow.workflow.WorkflowDtos.DefinitionView;
import com.docflow.workflow.WorkflowDtos.StepInput;
import com.docflow.workflow.WorkflowDtos.StepView;
import com.docflow.workflow.engine.Model;
import java.time.Clock;
import java.time.Duration;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Workflow definitions: versioned data. Creating a workflow makes version 1; every change is a new
 * version (the old ones stay, because reviews in progress are pinned to them). Reading is for
 * everyone in the tenant (to pick one when submitting); writing is for tenant admins.
 */
@Service
@Transactional(readOnly = true)
public class DefinitionService {

    private static final Duration MAX_DUE = Duration.ofDays(30);

    private final WorkflowDefinitions definitions;
    private final AuditTrail audit;
    private final Clock clock;

    DefinitionService(WorkflowDefinitions definitions, AuditTrail audit, Clock clock) {
        this.definitions = definitions;
        this.audit = audit;
        this.clock = clock;
    }

    public List<DefinitionView> latest(Actor actor) {
        return definitions.allLatest(actor.tenantId()).stream().map(DefinitionService::view).toList();
    }

    public List<DefinitionView> versions(Actor actor, String key) {
        List<DefinitionView> versions = definitions.versions(actor.tenantId(), key).stream().map(DefinitionService::view).toList();
        if (versions.isEmpty()) {
            throw new Errors.NotFoundException("Workflow", key);
        }
        return versions;
    }

    @Transactional
    public DefinitionView create(Actor actor, WorkflowDtos.CreateDefinition request) {
        List<WorkflowDefinition.Step> steps = steps(request.steps());
        definitions.lockKey(actor.tenantId(), request.key());
        if (definitions.latest(actor.tenantId(), request.key()).isPresent()) {
            throw new Errors.ConflictException("duplicate_key",
                    "A workflow \"" + request.key() + "\" exists already: publish a new version of it instead.");
        }
        return save(actor, request.key(), 1, request.name().strip(), steps);
    }

    /**
     * Publishes the next version of a workflow. {@code basedOnVersion} must be the latest: two admins
     * editing at once can't silently overwrite each other (409 {@code stale_version}).
     */
    @Transactional
    public DefinitionView newVersion(Actor actor, String key, WorkflowDtos.NewVersion request) {
        List<WorkflowDefinition.Step> steps = steps(request.steps());
        definitions.lockKey(actor.tenantId(), key);
        WorkflowDefinition latest = definitions.latest(actor.tenantId(), key)
                .orElseThrow(() -> new Errors.NotFoundException("Workflow", key));
        if (latest.version() != request.basedOnVersion()) {
            throw Errors.staleVersion("workflow");
        }
        return save(actor, key, latest.version() + 1, request.name().strip(), steps);
    }

    private DefinitionView save(Actor actor, String key, int version, String name, List<WorkflowDefinition.Step> steps) {
        long id = definitions.insert(actor, key, version, name, steps, clock.instant());
        audit.record(actor, "WORKFLOW_PUBLISHED", AuditEntity.WORKFLOW, key, null,
                Map.of("version", version, "name", name, "steps", steps.size()));
        return view(definitions.byId(actor.tenantId(), id).orElseThrow());
    }

    /** Checks the steps beyond what Bean Validation can see, numbering them 1, 2, 3... */
    private static List<WorkflowDefinition.Step> steps(List<StepInput> inputs) {
        List<WorkflowDefinition.Step> steps = new ArrayList<>();
        for (int i = 0; i < inputs.size(); i++) {
            StepInput input = inputs.get(i);
            String field = "steps[" + i + "]";
            ApproverRule approvers = rule(input.approvers(), field + ".approvers");
            Integer quorum = input.quorum();
            if (input.mode() == Model.StepMode.QUORUM) {
                if (quorum == null || quorum < 1 || quorum > 50) {
                    throw Errors.BusinessRuleException.forField("invalid_quorum", field + ".quorum",
                            "A QUORUM step needs a quorum between 1 and 50.");
                }
            } else if (quorum != null) {
                throw Errors.BusinessRuleException.forField("invalid_quorum", field + ".quorum",
                        "Only QUORUM steps have a quorum.");
            }
            Duration dueIn = dueIn(input.dueIn(), field + ".dueIn");
            ApproverRule escalateTo = input.escalateTo() == null ? null : rule(input.escalateTo(), field + ".escalateTo");
            steps.add(new WorkflowDefinition.Step(i + 1, input.name().strip(), approvers, input.mode(), quorum, dueIn, escalateTo));
        }
        return steps;
    }

    private static ApproverRule rule(ApproverRule rule, String field) {
        String value = rule.value() == null || rule.value().isBlank() ? null : rule.value().strip();
        if (rule.type() == ApproverRule.Type.OWNER_MANAGER) {
            if (value != null) {
                throw Errors.BusinessRuleException.forField("invalid_approvers", field + ".value",
                        "OWNER_MANAGER takes no value.");
            }
            return ApproverRule.ownerManager();
        }
        if (value == null) {
            throw Errors.BusinessRuleException.forField("invalid_approvers", field + ".value",
                    "Name the " + rule.type().name().toLowerCase(java.util.Locale.ROOT) + ".");
        }
        return new ApproverRule(rule.type(), value);
    }

    private static Duration dueIn(String text, String field) {
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            Duration duration = Duration.parse(text.strip());
            if (duration.toMinutes() < 1 || duration.compareTo(MAX_DUE) > 0 || duration.toSeconds() % 60 != 0) {
                throw Errors.BusinessRuleException.forField("invalid_due", field,
                        "A deadline is whole minutes, from PT1M to P30D.");
            }
            return duration;
        } catch (DateTimeParseException e) {
            throw Errors.BusinessRuleException.forField("invalid_due", field, "Use an ISO-8601 duration such as PT48H.");
        }
    }

    static DefinitionView view(WorkflowDefinition definition) {
        return new DefinitionView(definition.id(), definition.key(), definition.version(), definition.name(),
                definition.createdBy(), definition.createdAt(), definition.steps().stream()
                .map(s -> new StepView(s.number(), s.name(), s.approvers(), s.mode(), s.quorum(),
                        s.dueIn() == null ? null : s.dueIn().toString(), s.escalateTo()))
                .toList());
    }
}
