package com.docflow.folders;

/** Who an access-list entry is for (mirrors the CHECK constraint on {@code folder_acl.principal_type}). */
public enum PrincipalType {
    /** One person: their Keycloak username, e.g. "fred". */
    USER,
    /** Everyone in a Keycloak group, e.g. "legal" (the token's {@code groups} claim). */
    GROUP,
    /** Everyone with a realm role, e.g. "DIRECTOR". */
    ROLE
}
