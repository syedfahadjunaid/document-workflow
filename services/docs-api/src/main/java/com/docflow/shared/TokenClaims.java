package com.docflow.shared;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

/**
 * Reads what Keycloak says about the signed-in user. The realm's protocol mappers put these
 * top-level claims into every access and ID token:
 *
 * <ul>
 *   <li>{@code tenant_id}: the user attribute naming their company ("acme"). Only a Keycloak
 *       administrator can set it, so it is the one trusted source of the tenant; no request
 *       parameter or body ever chooses a tenant.</li>
 *   <li>{@code roles}: realm roles (Keycloak's standard {@code realm_access.roles} is read as a
 *       fallback). Only roles this app knows ({@link Role}) count.</li>
 *   <li>{@code groups}: group names ("legal"), used as principals in folder access lists.</li>
 * </ul>
 */
public final class TokenClaims {

    public static final String TENANT = "tenant_id";

    private TokenClaims() {}

    /** The claims of a bearer token or of a browser session's ID token; empty for anything else. */
    public static Map<String, Object> of(Authentication authentication) {
        if (authentication instanceof JwtAuthenticationToken jwt) {
            return jwt.getTokenAttributes();
        }
        if (authentication != null && authentication.getPrincipal() instanceof OidcUser user) {
            return user.getClaims();
        }
        return Map.of();
    }

    public static Optional<String> tenant(Map<String, Object> claims) {
        return claims.get(TENANT) instanceof String tenant && !tenant.isBlank() ? Optional.of(tenant) : Optional.empty();
    }

    public static List<GrantedAuthority> roleAuthorities(Map<String, Object> claims) {
        List<String> names = new ArrayList<>(stringList(claims.get("roles")));
        if (claims.get("realm_access") instanceof Map<?, ?> realmAccess) {
            names.addAll(stringList(realmAccess.get("roles")));
        }
        List<GrantedAuthority> authorities = new ArrayList<>();
        for (Role role : Role.values()) {
            if (names.contains(role.name())) {
                authorities.add(new SimpleGrantedAuthority(role.authority()));
            }
        }
        return authorities;
    }

    /** Group names; a full path such as "/legal" (if the mapper is set to full paths) becomes "legal". */
    public static List<String> groups(Map<String, Object> claims) {
        return stringList(claims.get("groups")).stream()
                .map(group -> group.startsWith("/") ? group.substring(group.lastIndexOf('/') + 1) : group)
                .filter(group -> !group.isBlank())
                .distinct()
                .toList();
    }

    private static List<String> stringList(Object value) {
        if (!(value instanceof Collection<?> values)) {
            return List.of();
        }
        List<String> strings = new ArrayList<>();
        for (Object item : values) {
            if (item instanceof String s) {
                strings.add(s);
            }
        }
        return strings;
    }
}
