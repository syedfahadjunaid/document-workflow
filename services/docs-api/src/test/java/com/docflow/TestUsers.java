package com.docflow;

import com.docflow.shared.Actor;
import com.docflow.shared.Role;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.springframework.http.HttpHeaders;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.core.oidc.OidcIdToken;
import org.springframework.security.oauth2.core.oidc.user.DefaultOidcUser;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

/**
 * The people in the tests, mirroring the demo users in the Keycloak realm (two tenants).
 * {@link User#bearer()} adds a real signed access token to a MockMvc request, so tests go
 * through the same token validation as production.
 */
public final class TestUsers {

    private TestUsers() {}

    /** @param tenantId null for a user whose token has no tenant_id claim */
    public record User(String tenantId, String username, Set<Role> roles, Set<String> groups) {

        public User {
            roles = Set.copyOf(roles);
            groups = Set.copyOf(groups);
        }

        /**
         * Signed in through the browser flow (an OIDC login session), for MockMvc requests. The
         * principal's name is {@code preferred_username}, as configured for the real Keycloak client.
         */
        public SecurityMockMvcRequestPostProcessors.OidcLoginRequestPostProcessor session() {
            List<GrantedAuthority> authorities = roles.stream()
                    .<GrantedAuthority>map(role -> new SimpleGrantedAuthority(role.authority()))
                    .toList();
            OidcIdToken.Builder idToken = OidcIdToken.withTokenValue("test-id-token")
                    .issuer(TestTokens.ISSUER)
                    .subject("sub-" + username)
                    .issuedAt(Instant.now())
                    .expiresAt(Instant.now().plusSeconds(300))
                    .claim("preferred_username", username)
                    .claim("name", username + " Example")
                    .claim("groups", List.copyOf(groups));
            if (tenantId != null) {
                idToken.claim("tenant_id", tenantId);
            }
            return SecurityMockMvcRequestPostProcessors.oidcLogin()
                    .oidcUser(new DefaultOidcUser(authorities, idToken.build(), "preferred_username"));
        }

        public RequestPostProcessor bearer() {
            String token = TestTokens.issue(this);
            return request -> {
                request.addHeader(HttpHeaders.AUTHORIZATION, "Bearer " + token);
                return request;
            };
        }

        /** The same person for direct service calls. */
        public Actor actor() {
            return new Actor(tenantId, username, roles, groups);
        }
    }

    // Tenant "acme"
    public static final User ALICE = new User("acme", "alice", Set.of(Role.ADMIN), Set.of("board"));
    public static final User FRED = new User("acme", "fred", Set.of(), Set.of("finance"));
    public static final User LIAM = new User("acme", "liam", Set.of(), Set.of("legal"));
    public static final User LENA = new User("acme", "lena", Set.of(), Set.of("legal"));
    public static final User DORA = new User("acme", "dora", Set.of(Role.DIRECTOR), Set.of("directors", "board"));
    /** A second director (only in tests): ALL steps with DIRECTOR then have two approvers. */
    public static final User VICTOR = new User("acme", "victor", Set.of(Role.DIRECTOR), Set.of("directors", "board"));
    public static final User AUDREY = new User("acme", "audrey", Set.of(Role.AUDITOR), Set.of());
    /** In the tenant, but in no group and with no role: sees only what names them personally. */
    public static final User NORA = new User("acme", "nora", Set.of(), Set.of());

    // Tenant "globex"
    public static final User GARY = new User("globex", "gary", Set.of(Role.ADMIN), Set.of());
    public static final User GWEN = new User("globex", "gwen", Set.of(), Set.of("finance"));

    /** A token without a tenant_id claim. */
    public static final User HOMELESS = new User(null, "hank", Set.of(), Set.of());
    /** A tenant this installation doesn't serve. */
    public static final User STRANGER = new User("initech", "ivan", Set.of(Role.ADMIN), Set.of());
}
