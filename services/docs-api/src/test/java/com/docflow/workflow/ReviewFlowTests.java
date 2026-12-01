package com.docflow.workflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.docflow.IntegrationTest;
import com.docflow.TestDirectory;
import com.docflow.TestUsers;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * The plan's demo flow, end to end over HTTP: a two-step review (legal: any one lawyer, then every
 * director), rejected by a director, resubmitted with version 2, approved, published, with the
 * emails that go with it.
 */
class ReviewFlowTests extends IntegrationTest {

    @Test
    void submitRejectResubmitApproveAndPublish() throws Exception {
        String title = unique("Travel policy ");
        long doc = reviewableDocument(TestUsers.FRED, title);

        // Submit for "policy-review" (seeded): step 1 legal ANY, step 2 DIRECTOR ALL.
        JsonNode review = read(submitReview(TestUsers.FRED, doc, "policy-review").andExpect(status().isCreated()));
        assertThat(review.get("status").asString()).isEqualTo("IN_PROGRESS");
        assertThat(review.get("workflowVersion").asInt()).isEqualTo(1);
        assertThat(stepState(review, 1)).isEqualTo("ACTIVE");
        assertThat(stepState(review, 2)).isEqualTo("WAITING");
        assertThat(taskStatuses(review, 1)).containsOnlyKeys("liam", "lena").containsValues("PENDING");
        assertThat(get("/api/documents/" + doc, TestUsers.FRED).get("status").asString()).isEqualTo("IN_REVIEW");
        eventually().untilAsserted(() -> assertThat(mail.to(TestDirectory.emailOf("lena"), "Please review: " + title)).hasSize(1));

        // Legal, ANY: Liam's approval decides the step; Lena's task closes.
        decide(TestUsers.LIAM, taskOn(TestUsers.LIAM, doc), "approve", "Fine by legal").andExpect(status().isOk());
        review = reviewOf(TestUsers.FRED, doc).get("current");
        assertThat(taskStatuses(review, 1)).containsEntry("liam", "APPROVED").containsEntry("lena", "CLOSED");
        assertThat(hasTaskOn(TestUsers.LENA, doc)).isFalse();
        assertThat(stepState(review, 2)).isEqualTo("ACTIVE");
        assertThat(taskStatuses(review, 2)).containsOnlyKeys("dora", "victor");

        // A director rejects: the document goes back to its author as a draft.
        decide(TestUsers.DORA, taskOn(TestUsers.DORA, doc), "reject", "The per diem is too high").andExpect(status().isOk());
        JsonNode reviews = reviewOf(TestUsers.FRED, doc);
        assertThat(reviews.get("current").isNull()).isTrue();
        JsonNode rejected = reviews.get("past").get(0);
        assertThat(rejected.get("status").asString()).isEqualTo("REJECTED");
        assertThat(rejected.get("decidedBy").asString()).isEqualTo("dora");
        assertThat(rejected.get("outcomeComment").asString()).isEqualTo("The per diem is too high");
        assertThat(taskStatuses(rejected, 2)).containsEntry("victor", "CLOSED");
        assertThat(get("/api/documents/" + doc, TestUsers.FRED).get("status").asString()).isEqualTo("DRAFT");
        eventually().untilAsserted(() -> assertThat(mail.to(TestDirectory.emailOf("fred"), "Changes requested: " + title))
                .singleElement().satisfies(m -> assertThat(m.getText()).contains("The per diem is too high")));

        // The author uploads version 2 and submits again; this time everyone approves.
        byte[] v2 = randomContent();
        upload(TestUsers.FRED, newVersion(doc, 1, v2), v2);
        JsonNode second = read(submitReview(TestUsers.FRED, doc, "policy-review").andExpect(status().isCreated()));
        assertThat(second.get("versionNumber").asInt()).isEqualTo(2);
        decide(TestUsers.LENA, taskOn(TestUsers.LENA, doc), "approve", null).andExpect(status().isOk());
        decide(TestUsers.DORA, taskOn(TestUsers.DORA, doc), "approve", null).andExpect(status().isOk());
        assertThat(get("/api/documents/" + doc, TestUsers.FRED).get("status").asString())
                .as("ALL: Victor still has to approve").isEqualTo("IN_REVIEW");
        decide(TestUsers.VICTOR, taskOn(TestUsers.VICTOR, doc), "approve", "Signed off").andExpect(status().isOk());

        JsonNode published = get("/api/documents/" + doc, TestUsers.FRED);
        assertThat(published.get("status").asString()).isEqualTo("PUBLISHED");
        assertThat(published.get("publishedVersionNumber").asInt()).isEqualTo(2);
        reviews = reviewOf(TestUsers.FRED, doc);
        assertThat(reviews.get("past").valueStream().map(r -> r.get("status").asString()).toList())
                .containsExactly("APPROVED", "REJECTED");
        assertThat(reviews.get("canSubmit").asBoolean()).as("published: nothing new to review").isFalse();
        eventually().untilAsserted(() -> assertThat(mail.to(TestDirectory.emailOf("fred"), "Published: " + title)).hasSize(1));

        List<String> history = get("/api/documents/" + doc + "/history", TestUsers.FRED).valueStream()
                .map(e -> e.get("action").asString()).toList();
        assertThat(history).contains("REVIEW_SUBMITTED", "TASK_APPROVED", "STEP_APPROVED", "TASK_REJECTED", "REVIEW_REJECTED",
                "REVIEW_APPROVED");
        assertThat(history.getFirst()).isEqualTo("REVIEW_APPROVED");
    }

    static String stepState(JsonNode review, int step) {
        return review.get("steps").get(step - 1).get("state").asString();
    }

    /** Assignee -> status of their latest task in the step. */
    static Map<String, String> taskStatuses(JsonNode review, int step) {
        Map<String, String> statuses = new LinkedHashMap<>();
        for (JsonNode task : review.get("steps").get(step - 1).get("tasks")) {
            statuses.put(task.get("assignee").asString(), task.get("status").asString());
        }
        return statuses;
    }
}
