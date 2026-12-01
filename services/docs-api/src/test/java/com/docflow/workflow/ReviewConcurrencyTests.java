package com.docflow.workflow;

import static com.docflow.workflow.ReviewFlowTests.taskStatuses;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.docflow.IntegrationTest;
import com.docflow.TestUsers;
import java.util.List;
import java.util.concurrent.Callable;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.JsonNode;

/**
 * Two approvers acting on the same review at the same moment. Every decision locks the review row
 * first, so they take turns: in an ANY step exactly one wins; in an ALL step both count.
 */
class ReviewConcurrencyTests extends IntegrationTest {

    @Test
    void inAnAnyStepExactlyOneOfTwoSimultaneousApprovalsWins() throws Exception {
        long doc = reviewableDocument(TestUsers.FRED, unique("Race ANY "));
        submitReview(TestUsers.FRED, doc, "policy-review").andExpect(status().isCreated());
        long liams = taskOn(TestUsers.LIAM, doc);
        long lenas = taskOn(TestUsers.LENA, doc);

        List<Integer> statuses = statuses(race(List.<Callable<MockHttpServletResponse>>of(
                () -> decide(TestUsers.LIAM, liams, "approve", null).andReturn().getResponse(),
                () -> decide(TestUsers.LENA, lenas, "approve", null).andReturn().getResponse())));

        assertThat(statuses).containsExactlyInAnyOrder(200, 409);
        JsonNode review = reviewOf(TestUsers.FRED, doc).get("current");
        assertThat(taskStatuses(review, 1).values()).containsExactlyInAnyOrder("APPROVED", "CLOSED");
        // Step 2 started once: one task per director, no duplicates.
        assertThat(review.get("steps").get(1).get("tasks")).hasSize(2);
    }

    @Test
    void inAnAllStepTwoSimultaneousApprovalsBothCount() throws Exception {
        long doc = reviewableDocument(TestUsers.FRED, unique("Race ALL "));
        submitReview(TestUsers.FRED, doc, "policy-review").andExpect(status().isCreated());
        decide(TestUsers.LIAM, taskOn(TestUsers.LIAM, doc), "approve", null).andExpect(status().isOk());
        long doras = taskOn(TestUsers.DORA, doc);
        long victors = taskOn(TestUsers.VICTOR, doc);

        List<Integer> statuses = statuses(race(List.<Callable<MockHttpServletResponse>>of(
                () -> decide(TestUsers.DORA, doras, "approve", null).andReturn().getResponse(),
                () -> decide(TestUsers.VICTOR, victors, "approve", null).andReturn().getResponse())));

        assertThat(statuses).containsExactly(200, 200);
        assertThat(get("/api/documents/" + doc, TestUsers.FRED).get("status").asString()).isEqualTo("PUBLISHED");
    }

    private static List<Integer> statuses(List<Object> outcomes) {
        return outcomes.stream().map(outcome -> {
            if (outcome instanceof MockHttpServletResponse response) {
                return response.getStatus();
            }
            throw new AssertionError("Request failed", (Throwable) outcome);
        }).toList();
    }
}
