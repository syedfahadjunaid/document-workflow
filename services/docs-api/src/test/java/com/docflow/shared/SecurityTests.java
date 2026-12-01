package com.docflow.shared;

import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.docflow.IntegrationTest;
import com.docflow.TestTokens;
import com.docflow.TestUsers;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

/** Bearer-token checks and the few role-gated endpoints. */
class SecurityTests extends IntegrationTest {

    @Test
    void noTokenNoAccess() throws Exception {
        mvc.perform(MockMvcRequestBuilders.get("/api/folders").header(HttpHeaders.AUTHORIZATION, "Bearer not-a-jwt"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void aTokenForAnotherApplicationIsRefused() throws Exception {
        String token = TestTokens.issue(TestUsers.FRED, TestTokens.ISSUER, "some-other-app");
        mvc.perform(MockMvcRequestBuilders.get("/api/folders").header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void aTokenFromAnotherIssuerIsRefused() throws Exception {
        String token = TestTokens.issue(TestUsers.FRED, "http://evil.example/realms/docflow", TestTokens.AUDIENCE);
        mvc.perform(MockMvcRequestBuilders.get("/api/folders").header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void theWholeAuditTrailIsForAuditorsAndAdmins() throws Exception {
        performGet("/api/audit", TestUsers.FRED).andExpect(status().isForbidden());
        performGet("/api/audit", TestUsers.AUDREY).andExpect(status().isOk());
        performGet("/api/audit", TestUsers.ALICE).andExpect(status().isOk());
    }

    @Test
    void anythingOutsideTheApiIsDenied() throws Exception {
        performGet("/internal/anything", TestUsers.ALICE).andExpect(status().isForbidden());
    }
}
