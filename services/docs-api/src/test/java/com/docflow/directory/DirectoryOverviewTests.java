package com.docflow.directory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.docflow.IntegrationTest;
import com.docflow.TestUsers;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** What the workflow designer offers to pick from: the tenant's people, groups and roles (admins). */
class DirectoryOverviewTests extends IntegrationTest {

    @Test
    void adminsSeeTheirTenantsPeopleAndTheGroupsAndRoles() throws Exception {
        JsonNode acme = get("/api/directory", TestUsers.ALICE);
        assertThat(acme.get("users").valueStream().map(u -> u.get("username").asString())).contains("fred", "liam", "dora")
                .doesNotContain("gary", "gwen");
        assertThat(acme.get("groups").valueStream().map(JsonNode::asString)).contains("legal", "finance");
        assertThat(acme.get("roles").valueStream().map(JsonNode::asString)).contains("DIRECTOR");

        JsonNode globex = get("/api/directory", TestUsers.GARY);
        assertThat(globex.get("users").valueStream().map(u -> u.get("username").asString())).contains("gwen").doesNotContain("fred");
        performGet("/api/directory", TestUsers.FRED).andExpect(status().isForbidden());
    }
}
