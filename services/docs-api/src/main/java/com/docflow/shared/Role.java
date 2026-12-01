package com.docflow.shared;

/**
 * The realm roles in Keycloak (realm {@code docflow}). Most permissions in this app don't come
 * from roles but from folder access lists (see the folders module); roles are for the few jobs
 * that span the whole tenant.
 *
 * <p>Checked with {@code @PreAuthorize("hasRole('AUDITOR')")} on controller methods, or in
 * services where the rule depends on the data (only an ADMIN creates root folders).
 */
public enum Role {
    /** Tenant administrator: creates root folders and has MANAGE on every folder of the tenant. */
    ADMIN,
    /** Reads the tenant's whole audit trail. */
    AUDITOR,
    /** Approver in review workflows (milestone 2); usable as a ROLE principal in access lists. */
    DIRECTOR;

    /** Spring Security's naming convention: {@code hasRole('X')} checks the authority "ROLE_X". */
    public String authority() {
        return "ROLE_" + name();
    }
}
