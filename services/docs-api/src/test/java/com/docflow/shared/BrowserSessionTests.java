package com.docflow.shared;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.docflow.IntegrationTest;
import com.docflow.TestUsers;
import jakarta.servlet.http.Cookie;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

/**
 * The web app's way in: a server-side session after a Keycloak sign-in (the API as
 * backend-for-frontend), with CSRF protection on everything that changes data.
 */
class BrowserSessionTests extends IntegrationTest {

    @Autowired
    ClientRegistrationRepository registrations;

    @Test
    void meTellsTheWebAppWhoIsSignedIn() throws Exception {
        mvc.perform(MockMvcRequestBuilders.get("/api/me").with(TestUsers.DORA.session()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.username").value("dora"))
                .andExpect(jsonPath("$.displayName").value("dora Example"))
                .andExpect(jsonPath("$.tenantId").value("acme"))
                .andExpect(jsonPath("$.roles[0]").value("DIRECTOR"))
                .andExpect(jsonPath("$.groups").value(Matchers.containsInAnyOrder("board", "directors")));
    }

    @Test
    void withoutASessionApiCallsGet401NotARedirect() throws Exception {
        // fetch() would follow a redirect to Keycloak invisibly; a 401 lets the SPA start a sign-in itself.
        mvc.perform(MockMvcRequestBuilders.get("/api/me")).andExpect(status().isUnauthorized());
    }

    @Test
    void stateChangingRequestsNeedTheCsrfToken() throws Exception {
        String body = json.writeValueAsString(Map.of("name", unique("Via the browser ")));

        mvc.perform(MockMvcRequestBuilders.post("/api/folders").with(TestUsers.ALICE.session())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isForbidden());

        mvc.perform(MockMvcRequestBuilders.post("/api/folders").with(TestUsers.ALICE.session()).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated());
    }

    @Test
    void tenantAndGroupsFromTheSessionWorkLikeTokenClaims() throws Exception {
        long folder = rootFolder(TestUsers.ALICE, unique("Session-"));
        setAcl(TestUsers.ALICE, folder, true, java.util.List.of(entry("GROUP", "legal", "VIEW")));

        mvc.perform(MockMvcRequestBuilders.get("/api/folders/" + folder).with(TestUsers.LENA.session()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.permission").value("VIEW"));
        mvc.perform(MockMvcRequestBuilders.get("/api/folders/" + folder).with(TestUsers.GWEN.session()))
                .andExpect(status().isNotFound());
    }

    @Test
    void aRealSessionCookieIsLoadedFromTheDatabase() throws Exception {
        // Starting a sign-in creates a server-side session (it holds the authorization request).
        var first = mvc.perform(MockMvcRequestBuilders.get("/oauth2/authorization/keycloak")).andReturn().getResponse();
        // The real server names it DOCFLOW_SESSION (HttpOnly, SameSite=Lax: checked by smoke-web.ps1).
        // MockMvc has no embedded server, so Spring Session keeps its default name there.
        Cookie session = first.getCookie("DOCFLOW_SESSION") != null ? first.getCookie("DOCFLOW_SESSION") : first.getCookie("SESSION");
        assertThat(session).as("Spring Session's cookie").isNotNull();

        // The next request brings the cookie back, so Spring Session loads the session from Postgres
        // (in a transaction) while Spring Security resolves who is calling. That once looped forever,
        // because starting the transaction asked the security context for the tenant. Not signed in
        // yet, so: a plain 401.
        mvc.perform(MockMvcRequestBuilders.get("/api/me").cookie(session)).andExpect(status().isUnauthorized());
    }

    @Test
    void signInStartsTheCodeFlowWithPkceAgainstKeycloak() throws Exception {
        var response = mvc.perform(MockMvcRequestBuilders.get("/oauth2/authorization/keycloak"))
                .andExpect(status().is3xxRedirection())
                .andReturn().getResponse();
        String location = URLDecoder.decode(response.getRedirectedUrl(), StandardCharsets.UTF_8);

        assertThat(location)
                .startsWith("http://localhost:8981/realms/docflow/protocol/openid-connect/auth?")
                .contains("client_id=docflow-web", "response_type=code", "code_challenge_method=S256", "code_challenge=",
                        "redirect_uri=http://localhost:5980/login/oauth2/code/keycloak", "scope=openid profile email");
    }

    @Test
    void signOutReturnsKeycloaksLogoutUrlForTheSpaToVisit() throws Exception {
        var keycloak = registrations.findByRegistrationId("keycloak");
        mvc.perform(MockMvcRequestBuilders.post("/logout")
                        .with(TestUsers.FRED.session().clientRegistration(keycloak))
                        .with(csrf()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.logoutUrl").value(Matchers.allOf(
                        Matchers.startsWith("http://localhost:8981/realms/docflow/protocol/openid-connect/logout?"),
                        Matchers.containsString("id_token_hint="),
                        Matchers.containsString("post_logout_redirect_uri=http://localhost:5980/"))));
    }
}
