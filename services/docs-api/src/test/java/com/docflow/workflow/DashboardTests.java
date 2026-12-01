package com.docflow.workflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.docflow.IntegrationTest;
import com.docflow.TestUsers;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * The review dashboard. Other tests' reviews share the tenant, so these use a workflow of their
 * own (its numbers are only this test's) and compare open-task counts before and after.
 */
class DashboardTests extends IntegrationTest {

    @Test
    void approvalTimesAndOutcomesPerWorkflow() throws Exception {
        String key = workflowOfMyOwn();
        long approved = reviewableDocument(TestUsers.FRED, unique("Fast-"));
        submit(approved, key);
        clock.advance(Duration.ofHours(10));
        decide(TestUsers.LIAM, taskOn(TestUsers.LIAM, approved), "approve", null).andExpect(status().isOk());

        long rejected = reviewableDocument(TestUsers.FRED, unique("No-"));
        submit(rejected, key);
        decide(TestUsers.LENA, taskOn(TestUsers.LENA, rejected), "reject", "Missing pages").andExpect(status().isOk());

        long waiting = reviewableDocument(TestUsers.FRED, unique("Waiting-"));
        submit(waiting, key);

        JsonNode dashboard = get("/api/dashboard?days=30", TestUsers.AUDREY);
        JsonNode mine = dashboard.get("workflows").valueStream().filter(w -> w.get("key").asString().equals(key))
                .findFirst().orElseThrow();
        assertThat(mine.get("approved").asLong()).isEqualTo(1);
        assertThat(mine.get("rejected").asLong()).isEqualTo(1);
        assertThat(mine.get("inProgress").asLong()).isEqualTo(1);
        assertThat(mine.get("averageApprovalHours").asDouble()).isCloseTo(10, within(0.1));
        assertThat(mine.get("medianApprovalHours").asDouble()).isCloseTo(10, within(0.1));
        assertThat(dashboard.get("weeks").valueStream().mapToLong(w -> w.get("approved").asLong()).sum()).isPositive();
        JsonNode liam = dashboard.get("approvers").valueStream().filter(a -> a.get("assignee").asString().equals("liam"))
                .findFirst().orElseThrow();
        assertThat(liam.get("approved").asLong()).isPositive();
        assertThat(liam.get("medianHours").isNull()).isFalse();
    }

    @Test
    void openTasksPerApproverWithOverdueOnes() throws Exception {
        long before = openFor("liam");
        String key = workflowOfMyOwn();
        long document = reviewableDocument(TestUsers.FRED, unique("Open-"));
        submit(document, key);
        assertThat(openFor("liam")).isEqualTo(before + 1);

        clock.advance(Duration.ofDays(3)); // the step was due within a day
        JsonNode overdue = get("/api/dashboard", TestUsers.ALICE).get("openTasks").valueStream()
                .filter(t -> t.get("assignee").asString().equals("liam")).findFirst().orElseThrow();
        assertThat(overdue.get("overdue").asLong()).isPositive();
        assertThat(get("/api/dashboard", TestUsers.ALICE).get("totals").get("overdueTasks").asLong()).isPositive();
    }

    @Test
    void onlyForAdminsAndAuditorsAndForASensiblePeriod() throws Exception {
        performGet("/api/dashboard", TestUsers.FRED).andExpect(status().isForbidden());
        performGet("/api/dashboard?days=0", TestUsers.ALICE)
                .andExpect(status().isUnprocessableContent()).andExpect(jsonPath("$.code").value("invalid_period"));
        assertThat(get("/api/dashboard", TestUsers.GARY).get("workflows").valueStream()
                .noneMatch(w -> w.get("key").asString().startsWith("dash-"))).as("another tenant's workflows").isTrue();
    }

    /** "Any one lawyer decides, within a day": a workflow only this test uses. */
    private String workflowOfMyOwn() throws Exception {
        String key = "dash-" + unique("").toLowerCase(java.util.Locale.ROOT);
        post("/api/workflow-definitions", TestUsers.ALICE, Map.of("key", key, "name", "Dashboard check", "steps", List.of(Map.of(
                "name", "Legal", "approvers", Map.of("type", "GROUP", "value", "legal"), "mode", "ANY", "dueIn", "P1D"))));
        return key;
    }

    private void submit(long document, String key) throws Exception {
        submitReview(TestUsers.FRED, document, key).andExpect(status().isCreated());
    }

    private long openFor(String assignee) throws Exception {
        return get("/api/dashboard", TestUsers.ALICE).get("openTasks").valueStream()
                .filter(t -> t.get("assignee").asString().equals(assignee))
                .mapToLong(t -> t.get("open").asLong()).sum();
    }
}
