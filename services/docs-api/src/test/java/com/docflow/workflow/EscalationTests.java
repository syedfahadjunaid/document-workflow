package com.docflow.workflow;

import static com.docflow.workflow.ReviewFlowTests.taskStatuses;
import static com.docflow.workflow.ReviewRulesTests.step;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.docflow.IntegrationTest;
import com.docflow.TestDirectory;
import com.docflow.TestUsers;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/** Overdue steps, escalated by the background job (run by hand, with a moved clock). */
class EscalationTests extends IntegrationTest {

    @Autowired
    ReviewEscalationJob job;

    @Test
    void anOverdueStepIsHandedToItsEscalationApprover() throws Exception {
        String key = workflow("Quick legal", List.of(step("Legal", "GROUP", "legal", "ALL", null, "PT30M",
                Map.of("type", "USER", "value", "alice"))));
        String title = unique("Urgent ");
        long doc = reviewableDocument(TestUsers.FRED, title);
        JsonNode review = read(submitReview(TestUsers.FRED, doc, key).andExpect(status().isCreated()));
        assertThat(review.get("steps").get(0).get("dueAt").isNull()).isFalse();
        long liams = taskOn(TestUsers.LIAM, doc);

        clock.advance(Duration.ofMinutes(20));
        job.escalateOverdue();
        assertThat(taskStatuses(reviewOf(TestUsers.FRED, doc).get("current"), 1)).containsValues("PENDING");

        clock.advance(Duration.ofMinutes(15)); // 35 minutes after submission
        job.escalateOverdue();

        JsonNode escalated = reviewOf(TestUsers.FRED, doc).get("current");
        assertThat(taskStatuses(escalated, 1)).containsEntry("liam", "EXPIRED").containsEntry("lena", "EXPIRED")
                .containsEntry("alice", "PENDING");
        assertThat(escalated.get("steps").get(0).get("escalated").asBoolean()).isTrue();
        decide(TestUsers.LIAM, liams, "approve", null).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("task_not_pending"));
        eventually().untilAsserted(() -> assertThat(mail.to(TestDirectory.emailOf("alice"), "escalated to you: " + title)).hasSize(1));

        clock.advance(Duration.ofHours(2));
        job.escalateOverdue(); // only once
        assertThat(reviewOf(TestUsers.FRED, doc).get("current").get("steps").get(0).get("tasks")).hasSize(3);

        // ALL would need both lawyers; the one escalation decision decides.
        decide(TestUsers.ALICE, taskOn(TestUsers.ALICE, doc), "approve", "Decided in their absence").andExpect(status().isOk());
        assertThat(get("/api/documents/" + doc, TestUsers.FRED).get("status").asString()).isEqualTo("PUBLISHED");
        assertThat(get("/api/documents/" + doc + "/history", TestUsers.FRED).valueStream()
                .map(e -> e.get("action").asString()).toList()).contains("STEP_ESCALATED");
    }

    @Test
    void withoutAnEscalationRuleTheOwnersManagerDecides() throws Exception {
        String key = workflow("Legal with deadline", List.of(step("Legal", "GROUP", "legal", "ANY", null, "PT1H", null)));
        long doc = reviewableDocument(TestUsers.FRED, unique("Late "));
        submitReview(TestUsers.FRED, doc, key).andExpect(status().isCreated());

        clock.advance(Duration.ofMinutes(61));
        job.escalateOverdue();

        assertThat(taskStatuses(reviewOf(TestUsers.FRED, doc).get("current"), 1)).containsEntry("dora", "PENDING");
    }

    @Test
    void aStepWithoutDeadlineIsNeverEscalated() throws Exception {
        long doc = reviewableDocument(TestUsers.FRED, unique("Patient "));
        submitReview(TestUsers.FRED, doc, "policy-review").andExpect(status().isCreated()); // legal step: no deadline

        clock.advance(Duration.ofDays(60));
        job.escalateOverdue();

        assertThat(taskStatuses(reviewOf(TestUsers.FRED, doc).get("current"), 1)).containsValues("PENDING")
                .doesNotContainValue("EXPIRED");
    }

    private String workflow(String name, List<Map<String, Object>> steps) throws Exception {
        String key = "esc-" + unique("w").toLowerCase(Locale.ROOT);
        perform("/api/workflow-definitions", TestUsers.ALICE, Map.of("key", key, "name", name, "steps", steps))
                .andExpect(status().isCreated());
        return key;
    }
}
