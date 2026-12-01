package com.docflow.workflow;

import com.docflow.directory.UserDirectory;
import com.docflow.directory.UserDirectory.DirectoryUser;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * Turns an {@link ApproverRule} into people, through the {@link UserDirectory} (always within one
 * tenant). The engine then leaves out the author and the submitter.
 */
@Component
class ApproverResolver {

    private final UserDirectory directory;

    ApproverResolver(UserDirectory directory) {
        this.directory = directory;
    }

    /** Usernames, in the directory's order. Empty if nobody matches (unknown group, no manager...). */
    List<String> resolve(String tenantId, ApproverRule rule, String documentOwner) {
        List<DirectoryUser> users = switch (rule.type()) {
            case ROLE -> directory.roleMembers(tenantId, rule.value());
            case GROUP -> directory.groupMembers(tenantId, rule.value());
            case USER -> directory.user(tenantId, rule.value()).stream().toList();
            case OWNER_MANAGER -> directory.user(tenantId, documentOwner)
                    .map(DirectoryUser::manager)
                    .flatMap(manager -> directory.user(tenantId, manager))
                    .stream().toList();
        };
        return users.stream().map(DirectoryUser::username).distinct().toList();
    }

    /**
     * Who decides when a step is overdue (or its approvers can no longer be found): the step's
     * escalation rule, else the owner's manager; if that finds nobody but the {@code excluded} (the
     * author and submitter), the tenant's admins.
     */
    List<String> escalation(String tenantId, WorkflowDefinition.Step step, String documentOwner, Set<String> excluded) {
        ApproverRule rule = Optional.ofNullable(step.escalateTo()).orElse(ApproverRule.ownerManager());
        List<String> people = resolve(tenantId, rule, documentOwner).stream().filter(p -> !excluded.contains(p)).toList();
        if (!people.isEmpty()) {
            return people;
        }
        return resolve(tenantId, new ApproverRule(ApproverRule.Type.ROLE, "ADMIN"), documentOwner).stream()
                .filter(p -> !excluded.contains(p)).toList();
    }

    boolean exists(String tenantId, String username) {
        return directory.user(tenantId, username).isPresent();
    }
}
