package com.docflow.directory;

import java.util.List;
import java.util.Optional;

/**
 * Who the people of a tenant are: the members of a group, the holders of a role, a user's manager
 * and email address. The review workflow needs it to turn a step's rule ("GROUP legal") into tasks
 * for real people, and notifications need the email addresses.
 *
 * <p>Every answer is limited to one tenant: Keycloak groups and roles are realm-wide, but a review in
 * Acme must never assign a task to someone at Globex.
 *
 * <p>Implemented by {@link KeycloakDirectory} (Keycloak's admin API); tests use an in-memory one.
 */
public interface UserDirectory {

    /**
     * @param manager the username in the user's {@code manager} attribute, or null
     */
    record DirectoryUser(String username, String displayName, String email, String manager) {}

    Optional<DirectoryUser> user(String tenantId, String username);

    List<DirectoryUser> groupMembers(String tenantId, String group);

    List<DirectoryUser> roleMembers(String tenantId, String role);

    /**
     * What a workflow step can name, for the designer's pickers.
     *
     * @param users  the tenant's (enabled) people
     * @param groups group names (realm-wide: the same names in every tenant)
     * @param roles  role names, without Keycloak's built-in ones
     */
    record Overview(List<DirectoryUser> users, List<String> groups, List<String> roles) {}

    Overview overview(String tenantId);
}
