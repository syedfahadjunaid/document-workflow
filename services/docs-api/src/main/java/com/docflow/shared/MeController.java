package com.docflow.shared;

import java.util.List;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * "Who am I?" The web app calls this first: 200 means there is a session (and tells it the
 * company, roles and groups), 401 means it should start a sign-in.
 *
 * <p>Roles and groups only shape the UI. Every endpoint still checks permissions on the server.
 */
@RestController
class MeController {

    private final Tenants tenants;

    MeController(Tenants tenants) {
        this.tenants = tenants;
    }

    /** @param displayName e.g. "Fred Finance"; the username when the token has no name */
    record MeResponse(String username, String displayName, String tenantId, String tenantName, List<Role> roles,
            List<String> groups) {}

    @GetMapping("/api/me")
    MeResponse me(Actor actor, Authentication authentication) {
        String name = null;
        if (authentication.getPrincipal() instanceof OidcUser user) {
            name = user.getFullName();                        // browser session: from the ID token
        } else if (authentication instanceof JwtAuthenticationToken jwt) {
            name = jwt.getToken().getClaimAsString("name");   // bearer token
        }
        String tenantName = tenants.find(actor.tenantId()).map(Tenants.Tenant::name).orElse(actor.tenantId());
        return new MeResponse(actor.username(), name == null || name.isBlank() ? actor.username() : name,
                actor.tenantId(), tenantName, actor.roles().stream().sorted().toList(),
                actor.groups().stream().sorted().toList());
    }
}
