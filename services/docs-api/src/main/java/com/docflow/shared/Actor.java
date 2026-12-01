package com.docflow.shared;

import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;

/**
 * Who is making the request: their tenant, username, roles and groups, all from their verified
 * token (or the browser session's ID token).
 *
 * <p>Controller methods declare an {@code Actor} parameter and get it from the security context
 * ({@link ActorArgumentResolver}), never from the request body, so nobody can act in someone
 * else's name or tenant. The username is what audit columns ({@code created_by}, {@code actor})
 * store.
 *
 * @param tenantId Keycloak's {@code tenant_id} claim, e.g. "acme"
 * @param username Keycloak's {@code preferred_username}, e.g. "fred"
 * @param roles    the realm roles this app knows
 * @param groups   Keycloak group names, e.g. ["legal"]
 */
public record Actor(String tenantId, String username, Set<Role> roles, Set<String> groups) {

    public Actor {
        // Immutable copies: a record's state shouldn't change under it.
        roles = Set.copyOf(roles);
        groups = Set.copyOf(groups);
    }

    /** Background work (e.g. expiring abandoned uploads) is recorded in this name. */
    public static Actor system(String tenantId) {
        return new Actor(tenantId, "system", Set.of(), Set.of());
    }

    public boolean has(Role role) {
        return roles.contains(role);
    }

    /** Role names as they appear in access lists ("DIRECTOR"). */
    public List<String> roleNames() {
        return roles.stream().map(Enum::name).sorted().toList();
    }

    /**
     * @throws Errors.ForbiddenException if the token has no tenant: such a user belongs to no
     *         company, so there is nothing they may see
     */
    public static Actor from(Authentication authentication) {
        Set<Role> roles = EnumSet.noneOf(Role.class);
        for (GrantedAuthority authority : authentication.getAuthorities()) {
            for (Role role : Role.values()) {
                if (role.authority().equals(authority.getAuthority())) {
                    roles.add(role);
                }
            }
        }
        var claims = TokenClaims.of(authentication);
        String tenant = TokenClaims.tenant(claims).orElseThrow(() -> new Errors.ForbiddenException("no_tenant",
                "Your account isn't assigned to a company (no tenant_id). Ask an administrator."));
        return new Actor(tenant, authentication.getName(), roles, Set.copyOf(TokenClaims.groups(claims)));
    }
}
