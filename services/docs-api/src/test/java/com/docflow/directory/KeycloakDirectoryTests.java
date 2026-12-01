package com.docflow.directory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import com.docflow.shared.DocflowProperties;
import com.docflow.shared.Errors;
import java.time.Clock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.ExpectedCount;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

/**
 * The Keycloak-backed directory against a fake Keycloak (MockRestServiceServer): the
 * client-credentials token, the admin API calls, tenant filtering, and failures.
 */
class KeycloakDirectoryTests {

    private static final String REALM = "http://keycloak:8080/realms/docflow";
    private static final String ADMIN = "http://keycloak:8080/admin/realms/docflow";

    private MockRestServiceServer keycloak;
    private KeycloakDirectory directory;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder();
        keycloak = MockRestServiceServer.bindTo(builder).build();
        DocflowProperties props = new DocflowProperties("http://localhost:5980",
                new DocflowProperties.Keycloak(REALM, REALM, "docflow-api", "docflow-web", "web-secret", ADMIN,
                        "docflow-directory", "directory-secret"),
                null, null, null, null, null, null, null, null, null, null);
        directory = new KeycloakDirectory(builder, props, Clock.systemUTC());
    }

    @Test
    void groupMembersAreFilteredToTheTenantAndToEnabledUsers() {
        expectToken();
        keycloak.expect(requestTo(ADMIN + "/groups?search=legal&exact=true&briefRepresentation=true"))
                .andExpect(header("Authorization", "Bearer token-1"))
                .andRespond(json("[{\"id\": \"g-1\", \"name\": \"legal\"}]"));
        keycloak.expect(requestTo(ADMIN + "/groups/g-1/members?briefRepresentation=false&max=1000"))
                .andRespond(json("""
                        [{"username": "liam", "enabled": true, "firstName": "Liam", "lastName": "Legal", "email": "liam@acme.test",
                          "attributes": {"tenant_id": ["acme"], "manager": ["dora"]}},
                         {"username": "gail", "enabled": true, "attributes": {"tenant_id": ["globex"]}},
                         {"username": "old", "enabled": false, "attributes": {"tenant_id": ["acme"]}}]
                        """));

        var members = directory.groupMembers("acme", "legal");

        assertThat(members).singleElement().satisfies(liam -> {
            assertThat(liam.username()).isEqualTo("liam");
            assertThat(liam.displayName()).isEqualTo("Liam Legal");
            assertThat(liam.email()).isEqualTo("liam@acme.test");
            assertThat(liam.manager()).isEqualTo("dora");
        });
        keycloak.verify();
    }

    @Test
    void theTokenIsReusedAndAnUnknownRoleHasNoMembers() {
        expectToken(); // exactly once for both calls
        keycloak.expect(requestTo(ADMIN + "/roles/DIRECTOR/users?briefRepresentation=false&max=1000"))
                .andRespond(json("[{\"username\": \"dora\", \"enabled\": true, \"attributes\": {\"tenant_id\": [\"acme\"]}}]"));
        keycloak.expect(requestTo(ADMIN + "/roles/NOPE/users?briefRepresentation=false&max=1000"))
                .andRespond(withStatus(HttpStatus.NOT_FOUND));

        assertThat(directory.roleMembers("acme", "DIRECTOR")).extracting(UserDirectory.DirectoryUser::username).containsExactly("dora");
        assertThat(directory.roleMembers("acme", "NOPE")).isEmpty();
        keycloak.verify();
    }

    @Test
    void aUserOfAnotherTenantIsNotFound() {
        expectToken();
        keycloak.expect(requestTo(ADMIN + "/users?username=gwen&exact=true&briefRepresentation=false"))
                .andRespond(json("[{\"username\": \"gwen\", \"enabled\": true, \"attributes\": {\"tenant_id\": [\"globex\"]}}]"));

        assertThat(directory.user("acme", "gwen")).isEmpty();
    }

    @Test
    void keycloakFailingIsAnErrorNotAnEmptyAnswer() {
        expectToken();
        keycloak.expect(requestTo(ADMIN + "/groups?search=legal&exact=true&briefRepresentation=true"))
                .andRespond(withStatus(HttpStatus.FORBIDDEN));

        assertThatThrownBy(() -> directory.groupMembers("acme", "legal")).isInstanceOf(Errors.ServiceUnavailableException.class);
    }

    @Test
    void theOverviewListsTheTenantsPeopleAndTheGroupsAndRolesWithoutKeycloaksOwn() {
        expectToken();
        keycloak.expect(requestTo(ADMIN + "/users?q=tenant_id%3Aacme&briefRepresentation=false&max=1000"))
                .andRespond(json("""
                        [{"username": "liam", "enabled": true, "firstName": "Liam", "attributes": {"tenant_id": ["acme"]}},
                         {"username": "alice", "enabled": true, "attributes": {"tenant_id": ["acme"]}},
                         {"username": "gail", "enabled": true, "attributes": {"tenant_id": ["globex"]}}]
                        """));
        keycloak.expect(requestTo(ADMIN + "/groups?briefRepresentation=true&max=1000"))
                .andRespond(json("[{\"name\": \"legal\"}, {\"name\": \"finance\"}]"));
        keycloak.expect(requestTo(ADMIN + "/roles?briefRepresentation=true&max=1000"))
                .andRespond(json("""
                        [{"name": "DIRECTOR"}, {"name": "offline_access"}, {"name": "uma_authorization"},
                         {"name": "default-roles-docflow"}, {"name": "ADMIN"}]
                        """));

        UserDirectory.Overview overview = directory.overview("acme");
        assertThat(overview.users()).extracting(UserDirectory.DirectoryUser::username).containsExactly("alice", "liam");
        assertThat(overview.groups()).containsExactly("finance", "legal");
        assertThat(overview.roles()).containsExactly("ADMIN", "DIRECTOR");
    }

    private void expectToken() {
        keycloak.expect(ExpectedCount.once(), requestTo(REALM + "/protocol/openid-connect/token"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().formDataContains(java.util.Map.of("grant_type", "client_credentials",
                        "client_id", "docflow-directory", "client_secret", "directory-secret")))
                .andRespond(json("{\"access_token\": \"token-1\", \"expires_in\": 300}"));
    }

    private static org.springframework.test.web.client.ResponseCreator json(String body) {
        return withSuccess(body, MediaType.APPLICATION_JSON);
    }
}
