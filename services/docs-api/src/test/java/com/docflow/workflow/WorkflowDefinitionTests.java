package com.docflow.workflow;

import static com.docflow.workflow.ReviewRulesTests.step;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.docflow.IntegrationTest;
import com.docflow.TestUsers;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** Workflow definitions: versioned, immutable, per tenant, written by admins only. */
class WorkflowDefinitionTests extends IntegrationTest {

    @Test
    void eachTenantSeesItsOwnWorkflows() throws Exception {
        JsonNode acme = get("/api/workflow-definitions", TestUsers.FRED);
        JsonNode policy = acme.valueStream().filter(d -> d.get("key").asString().equals("policy-review")).findFirst().orElseThrow();
        assertThat(policy.get("steps")).hasSize(2);
        assertThat(policy.get("steps").get(1).get("dueIn").asString()).isEqualTo("PT48H");
        assertThat(policy.get("steps").get(1).get("escalateTo").get("value").asString()).isEqualTo("ADMIN");

        List<String> globex = get("/api/workflow-definitions", TestUsers.GWEN).valueStream().map(d -> d.get("key").asString()).toList();
        assertThat(globex).contains("manager-approval").doesNotContain("policy-review");
    }

    @Test
    void anAdminPublishesVersionsAndTheOldOnesStay() throws Exception {
        String key = "versions-" + unique("v").toLowerCase(Locale.ROOT);
        Map<String, Object> legal = step("Legal", "GROUP", "legal", "ANY", null, null, null);
        JsonNode v1 = read(perform("/api/workflow-definitions", TestUsers.ALICE,
                Map.of("key", key, "name", "Versions", "steps", List.of(legal))).andExpect(status().isCreated()));
        assertThat(v1.get("version").asInt()).isEqualTo(1);

        JsonNode v2 = read(performPut("/api/workflow-definitions/" + key, TestUsers.ALICE, Map.of("basedOnVersion", 1,
                "name", "Versions, now with a director", "steps", List.of(legal, step("Director", "ROLE", "DIRECTOR", "ANY",
                        null, "P2D", null)))).andExpect(status().isOk()));
        assertThat(v2.get("version").asInt()).isEqualTo(2);

        performPut("/api/workflow-definitions/" + key, TestUsers.ALICE, Map.of("basedOnVersion", 1, "name", "Stale",
                "steps", List.of(legal))).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("stale_version"));
        perform("/api/workflow-definitions", TestUsers.ALICE, Map.of("key", key, "name", "Again", "steps", List.of(legal)))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("duplicate_key"));
        assertThat(get("/api/workflow-definitions/" + key + "/versions", TestUsers.FRED).valueStream()
                .map(d -> d.get("version").asInt()).toList()).containsExactly(1, 2);
    }

    @Test
    void onlyAdminsWriteDefinitions() throws Exception {
        perform("/api/workflow-definitions", TestUsers.FRED, Map.of("key", "mine", "name", "Mine",
                "steps", List.of(step("Me", "USER", "fred", "ANY", null, null, null)))).andExpect(status().isForbidden());
    }

    @Test
    void stepsAreValidated() throws Exception {
        expectInvalid(step("Q", "GROUP", "legal", "QUORUM", null, null, null), "steps[0].quorum");
        expectInvalid(step("A", "GROUP", "legal", "ANY", 2, null, null), "steps[0].quorum");
        expectInvalid(step("D", "GROUP", "legal", "ANY", null, "tomorrow", null), "steps[0].dueIn");
        expectInvalid(step("D", "GROUP", "legal", "ANY", null, "PT30S", null), "steps[0].dueIn");
        expectInvalid(step("M", "OWNER_MANAGER", "dora", "ANY", null, null, null), "steps[0].approvers.value");
        expectInvalid(step("G", "GROUP", " ", "ANY", null, null, null), "steps[0].approvers.value");
        perform("/api/workflow-definitions", TestUsers.ALICE, Map.of("key", "empty-steps", "name", "Empty", "steps", List.of()))
                .andExpect(status().isBadRequest());
        perform("/api/workflow-definitions", TestUsers.ALICE, Map.of("key", "Bad Key", "name", "Bad",
                "steps", List.of(step("G", "GROUP", "legal", "ANY", null, null, null)))).andExpect(status().isBadRequest());
    }

    @Test
    void definitionsCannotBeEditedInTheDatabaseEither() {
        assertThatThrownBy(() -> superuser().sql("UPDATE workflow_steps SET mode = 'ANY' WHERE tenant_id = 'acme'").update())
                .hasStackTraceContaining("workflow_steps is append-only");
        assertThatThrownBy(() -> superuser().sql("DELETE FROM workflow_definitions WHERE tenant_id = 'acme'").update())
                .hasStackTraceContaining("workflow_definitions is append-only");
    }

    private void expectInvalid(Map<String, Object> step, String field) throws Exception {
        perform("/api/workflow-definitions", TestUsers.ALICE, Map.of("key", "invalid-" + unique("i").toLowerCase(Locale.ROOT),
                "name", "Invalid", "steps", List.of(step)))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.errors[0].field").value(field));
    }
}
