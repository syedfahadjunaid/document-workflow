package com.docflow.directory;

import com.docflow.shared.DocflowProperties;
import com.docflow.shared.Errors;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

/**
 * The user directory, read from Keycloak's admin REST API.
 *
 * <ul>
 *   <li><b>Authentication</b>: the confidential client {@code docflow-directory} gets a token with the
 *       client-credentials grant. Its service account holds read-only realm-management roles only
 *       (view-users, query-users, query-groups, and view-realm, which listing a role's members needs),
 *       and its default client scope {@code kc-admin-api} gives the token the audience Keycloak 26.4+
 *       requires for admin API calls. The token is cached until shortly before it expires.</li>
 *   <li><b>Tenants</b>: groups and roles are realm-wide, so every answer is filtered to users whose
 *       {@code tenant_id} attribute is the caller's tenant (and who are enabled).</li>
 *   <li><b>Failures</b>: Keycloak unreachable or refusing becomes a 503 for the caller; it never
 *       silently means "nobody".</li>
 * </ul>
 */
@Component
class KeycloakDirectory implements UserDirectory {

    private static final int MAX_MEMBERS = 1000;

    private final RestClient http;
    private final DocflowProperties.Keycloak keycloak;
    private final Clock clock;
    private volatile String token;
    private volatile Instant tokenExpiresAt = Instant.MIN;

    /** Uses Spring Boot's RestClient.Builder when there is one (metrics, timeouts), else a plain one. */
    @Autowired
    KeycloakDirectory(ObjectProvider<RestClient.Builder> builders, DocflowProperties props, Clock clock) {
        this(builders.getIfAvailable(RestClient::builder), props, clock);
    }

    KeycloakDirectory(RestClient.Builder builder, DocflowProperties props, Clock clock) {
        this.http = builder.build();
        this.keycloak = props.keycloak();
        this.clock = clock;
    }

    @Override
    public Optional<DirectoryUser> user(String tenantId, String username) {
        JsonNode users = get(keycloak.adminUri() + "/users?username={username}&exact=true&briefRepresentation=false", username);
        return inTenant(users, tenantId).stream().filter(u -> u.username().equals(username)).findFirst();
    }

    @Override
    public List<DirectoryUser> groupMembers(String tenantId, String group) {
        JsonNode groups = get(keycloak.adminUri() + "/groups?search={name}&exact=true&briefRepresentation=true", group);
        for (JsonNode candidate : groups) {
            if (group.equals(candidate.path("name").asString())) {
                JsonNode members = get(keycloak.adminUri() + "/groups/{id}/members?briefRepresentation=false&max=" + MAX_MEMBERS,
                        candidate.path("id").asString());
                return inTenant(members, tenantId);
            }
        }
        return List.of(); // no such group
    }

    @Override
    public List<DirectoryUser> roleMembers(String tenantId, String role) {
        try {
            JsonNode users = get(keycloak.adminUri() + "/roles/{role}/users?briefRepresentation=false&max=" + MAX_MEMBERS, role);
            return inTenant(users, tenantId);
        } catch (Errors.ServiceUnavailableException e) {
            if (e.getCause() instanceof HttpClientErrorException.NotFound) {
                return List.of(); // no such role
            }
            throw e;
        }
    }

    @Override
    public Overview overview(String tenantId) {
        JsonNode users = get(keycloak.adminUri() + "/users?q={q}&briefRepresentation=false&max=" + MAX_MEMBERS, "tenant_id:" + tenantId);
        List<String> groups = new ArrayList<>();
        for (JsonNode group : get(keycloak.adminUri() + "/groups?briefRepresentation=true&max=" + MAX_MEMBERS)) {
            groups.add(group.path("name").asString());
        }
        List<String> roles = new ArrayList<>();
        for (JsonNode role : get(keycloak.adminUri() + "/roles?briefRepresentation=true&max=" + MAX_MEMBERS)) {
            String name = role.path("name").asString();
            // Keycloak's own: every user has them, so they'd make useless approver rules.
            if (!name.equals("offline_access") && !name.equals("uma_authorization") && !name.startsWith("default-roles-")) {
                roles.add(name);
            }
        }
        List<DirectoryUser> people = new ArrayList<>(inTenant(users, tenantId));
        people.sort(java.util.Comparator.comparing(DirectoryUser::username));
        groups.sort(null);
        roles.sort(null);
        return new Overview(people, groups, roles);
    }

    // ---- HTTP ---------------------------------------------------------------------------------------

    private JsonNode get(String uriTemplate, Object... variables) {
        try {
            JsonNode body = http.get().uri(uriTemplate, variables)
                    .headers(headers -> headers.setBearerAuth(accessToken()))
                    .accept(MediaType.APPLICATION_JSON)
                    .retrieve()
                    .body(JsonNode.class);
            return body == null ? JsonNodeFactory.instance.arrayNode() : body;
        } catch (RestClientException e) {
            throw new Errors.ServiceUnavailableException("The user directory (Keycloak) can't be reached. Try again shortly.", e);
        }
    }

    /** A client-credentials token for the directory's service account, cached until 30 s before it expires. */
    private String accessToken() {
        Instant now = clock.instant();
        String cached = token;
        if (cached != null && now.isBefore(tokenExpiresAt)) {
            return cached;
        }
        synchronized (this) {
            if (token != null && now.isBefore(tokenExpiresAt)) {
                return token;
            }
            MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
            form.add("grant_type", "client_credentials");
            form.add("client_id", keycloak.directoryClientId());
            form.add("client_secret", keycloak.directoryClientSecret());
            JsonNode response = http.post().uri(keycloak.backchannelUri() + "/protocol/openid-connect/token")
                    .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .body(form)
                    .retrieve()
                    .onStatus(HttpStatusCode::isError, (request, reply) -> {
                        throw new Errors.ServiceUnavailableException(
                                "The user directory refused this service's credentials (HTTP " + reply.getStatusCode().value() + ").",
                                null);
                    })
                    .body(JsonNode.class);
            if (response == null || !response.hasNonNull("access_token")) {
                throw new Errors.ServiceUnavailableException("The user directory returned no token.", null);
            }
            token = response.get("access_token").asString();
            tokenExpiresAt = now.plusSeconds(Math.max(0, response.path("expires_in").asLong(60) - 30));
            return token;
        }
    }

    // ---- mapping --------------------------------------------------------------------------------------

    /** Keycloak user representations -> enabled users of this tenant. */
    private static List<DirectoryUser> inTenant(JsonNode users, String tenantId) {
        List<DirectoryUser> result = new ArrayList<>();
        for (JsonNode user : users) {
            if (!user.path("enabled").asBoolean(true) || !tenantId.equals(firstAttribute(user, "tenant_id"))) {
                continue;
            }
            String first = user.path("firstName").asString("");
            String last = user.path("lastName").asString("");
            String name = (first + " " + last).strip();
            String username = user.path("username").asString();
            result.add(new DirectoryUser(username, name.isEmpty() ? username : name,
                    user.hasNonNull("email") ? user.get("email").asString() : null, firstAttribute(user, "manager")));
        }
        return result;
    }

    private static String firstAttribute(JsonNode user, String name) {
        JsonNode values = user.path("attributes").path(name);
        return values.isArray() && !values.isEmpty() ? values.get(0).asString() : null;
    }
}
