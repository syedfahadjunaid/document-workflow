package com.docflow.workflow;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * Who approves a step (or takes over an overdue one), as a rule resolved to people when the step
 * starts: membership can change between defining a workflow and running it.
 *
 * @param value the role, group or username; null for OWNER_MANAGER
 */
public record ApproverRule(@NotNull Type type, @Size(max = 100) String value) {

    /** Mirrors the CHECK constraints on {@code workflow_steps.approver_type} and {@code escalate_type}. */
    public enum Type {
        /** Everyone with this realm role, e.g. DIRECTOR. */
        ROLE,
        /** Everyone in this Keycloak group, e.g. legal. */
        GROUP,
        /** One named person. */
        USER,
        /** The document owner's manager (their "manager" user attribute). */
        OWNER_MANAGER
    }

    public static ApproverRule ownerManager() {
        return new ApproverRule(Type.OWNER_MANAGER, null);
    }

    @Override
    public String toString() {
        return type == Type.OWNER_MANAGER ? "the owner's manager" : type.name().toLowerCase(java.util.Locale.ROOT) + " " + value;
    }
}
