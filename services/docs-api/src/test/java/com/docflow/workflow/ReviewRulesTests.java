package com.docflow.workflow;

import static com.docflow.workflow.ReviewFlowTests.stepState;
import static com.docflow.workflow.ReviewFlowTests.taskStatuses;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.docflow.IntegrationTest;
import com.docflow.TestUsers;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** The review rules, one at a time: who may decide, what a review freezes, delegation, modes, pinning. */
class ReviewRulesTests extends IntegrationTest {

    @Test
    void aDocumentUnderReviewTakesNoNewVersions() throws Exception {
        long doc = reviewableDocument(TestUsers.FRED, unique("Frozen "));
        submitReview(TestUsers.FRED, doc, "policy-review").andExpect(status().isCreated());

        perform("/api/uploads", TestUsers.FRED, newVersion(doc, 1, randomContent()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("invalid_transition"));
        submitReview(TestUsers.FRED, doc, "policy-review")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("invalid_transition"));
    }

    @Test
    void nobodyReviewsTheirOwnDocument() throws Exception {
        // Liam (legal) wrote it: only Lena gets the legal task.
        long liams = reviewableDocument(TestUsers.LIAM, unique("Liam's "));
        JsonNode review = read(submitReview(TestUsers.LIAM, liams, "policy-review").andExpect(status().isCreated()));
        assertThat(taskStatuses(review, 1)).containsOnlyKeys("lena");

        // Alice (an admin, on the board) submits Fred's document: the submitter is left out too.
        createWorkflow("board-" + unique("q").toLowerCase(java.util.Locale.ROOT), "Board quorum",
                List.of(step("Board", "GROUP", "board", "QUORUM", 2, null, null)));
        String key = lastKey;
        long freds = reviewableDocument(TestUsers.FRED, unique("Fred's "));
        JsonNode boardReview = read(submitReview(TestUsers.ALICE, freds, key).andExpect(status().isCreated()));
        assertThat(taskStatuses(boardReview, 1)).containsOnlyKeys("dora", "victor");
    }

    @Test
    void aReviewNeedsEnoughApproversOrItDoesNotStart() throws Exception {
        createWorkflow("nobody-" + unique("n").toLowerCase(java.util.Locale.ROOT), "Nobody",
                List.of(step("Ghosts", "GROUP", "no-such-group", "ANY", null, null, null)));
        long doc = reviewableDocument(TestUsers.FRED, unique("Lonely "));

        submitReview(TestUsers.FRED, doc, lastKey)
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("not_enough_approvers"));
        assertThat(get("/api/documents/" + doc, TestUsers.FRED).get("status").asString()).isEqualTo("DRAFT");
        assertThat(reviewOf(TestUsers.FRED, doc).get("past")).isEmpty();
        submitReview(TestUsers.FRED, doc, "no-such-workflow")
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("unknown_workflow"));
    }

    @Test
    void onlyTheAssigneeDecidesOnceAndARejectionSaysWhy() throws Exception {
        long doc = reviewableDocument(TestUsers.FRED, unique("Rules "));
        submitReview(TestUsers.FRED, doc, "policy-review").andExpect(status().isCreated());
        long liams = taskOn(TestUsers.LIAM, doc);

        decide(TestUsers.LENA, liams, "approve", null).andExpect(status().isNotFound());
        decide(TestUsers.FRED, liams, "approve", null).andExpect(status().isNotFound());
        decide(TestUsers.LIAM, liams, "reject", "  ")
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("comment_required"));
        decide(TestUsers.LIAM, liams, "approve", null).andExpect(status().isOk());
        decide(TestUsers.LIAM, liams, "reject", "changed my mind")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("task_not_pending"));
    }

    @Test
    void theSubmitterCanWithdrawAReviewerCannot() throws Exception {
        long doc = reviewableDocument(TestUsers.FRED, unique("Withdrawn "));
        long reviewId = read(submitReview(TestUsers.FRED, doc, "policy-review")).get("id").asLong();
        assertThat(reviewOf(TestUsers.LIAM, doc).get("current").get("canWithdraw").asBoolean()).isFalse();

        perform("/api/reviews/" + reviewId + "/withdraw", TestUsers.LIAM, Map.of())
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("not_allowed"));
        JsonNode withdrawn = post("/api/reviews/" + reviewId + "/withdraw", TestUsers.FRED, Map.of());

        assertThat(withdrawn.get("status").asString()).isEqualTo("CANCELLED");
        assertThat(taskStatuses(withdrawn, 1)).containsValues("CLOSED");
        assertThat(get("/api/documents/" + doc, TestUsers.FRED).get("status").asString()).isEqualTo("DRAFT");
        assertThat(hasTaskOn(TestUsers.LIAM, doc)).isFalse();
    }

    @Test
    void reviewersMayReadTheDocumentWithoutFolderPermission() throws Exception {
        long doc = reviewableDocument(TestUsers.FRED, unique("Reviewer access "));
        performGet("/api/documents/" + doc, TestUsers.DORA).andExpect(status().isNotFound());

        submitReview(TestUsers.FRED, doc, "policy-review").andExpect(status().isCreated());
        decide(TestUsers.LIAM, taskOn(TestUsers.LIAM, doc), "approve", null).andExpect(status().isOk());

        // Dora (director) now has a task: she may read the document and download it, nothing more.
        JsonNode asReviewer = get("/api/documents/" + doc, TestUsers.DORA);
        assertThat(asReviewer.get("permission").asString()).isEqualTo("VIEW");
        assertThat(asReviewer.get("allowedActions")).isEmpty();
        performGet("/api/documents/" + doc + "/versions/1/download-url", TestUsers.DORA).andExpect(status().isOk());
        assertThat(reviewOf(TestUsers.DORA, doc).get("current").get("myTaskId").isNull()).isFalse();
        performGet("/api/documents/" + doc, TestUsers.NORA).andExpect(status().isNotFound());
        performGet("/api/documents/" + doc + "/reviews", TestUsers.NORA).andExpect(status().isNotFound());
    }

    @Test
    void aTaskCanBeDelegatedButNotToTheAuthorOrSomeoneAlreadyDeciding() throws Exception {
        long doc = reviewableDocument(TestUsers.FRED, unique("Delegated "));
        submitReview(TestUsers.FRED, doc, "policy-review").andExpect(status().isCreated());
        long liams = taskOn(TestUsers.LIAM, doc);

        delegate(TestUsers.LIAM, liams, "fred").andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("self_approval"));
        delegate(TestUsers.LIAM, liams, "lena").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("already_approver"));
        delegate(TestUsers.LIAM, liams, "ghost").andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("unknown_user"));
        delegate(TestUsers.LIAM, liams, "gwen").andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("unknown_user")); // another tenant: unknown here

        JsonNode handed = read(delegate(TestUsers.LIAM, liams, "audrey").andExpect(status().isOk()));
        JsonNode liamsTask = handed.get("steps").get(0).get("tasks").valueStream()
                .filter(t -> t.get("assignee").asString().equals("liam")).findFirst().orElseThrow();
        assertThat(liamsTask.get("status").asString()).isEqualTo("DELEGATED");
        assertThat(liamsTask.get("delegatedTo").asString()).isEqualTo("audrey");
        assertThat(hasTaskOn(TestUsers.LIAM, doc)).isFalse();

        decide(TestUsers.AUDREY, taskOn(TestUsers.AUDREY, doc), "approve", "For Liam").andExpect(status().isOk());
        assertThat(stepState(reviewOf(TestUsers.FRED, doc).get("current"), 1)).isEqualTo("APPROVED");
    }

    @Test
    void aQuorumStepNeedsThatManyApprovals() throws Exception {
        createWorkflow("quorum-" + unique("q").toLowerCase(java.util.Locale.ROOT), "Board quorum",
                List.of(step("Board", "GROUP", "board", "QUORUM", 2, null, null)));
        long doc = reviewableDocument(TestUsers.FRED, unique("Quorum "));
        submitReview(TestUsers.FRED, doc, lastKey).andExpect(status().isCreated());

        decide(TestUsers.ALICE, taskOn(TestUsers.ALICE, doc), "reject", "Not convinced").andExpect(status().isOk());
        assertThat(get("/api/documents/" + doc, TestUsers.FRED).get("status").asString())
                .as("2 of the remaining 2 can still approve").isEqualTo("IN_REVIEW");
        decide(TestUsers.DORA, taskOn(TestUsers.DORA, doc), "approve", null).andExpect(status().isOk());
        decide(TestUsers.VICTOR, taskOn(TestUsers.VICTOR, doc), "approve", null).andExpect(status().isOk());

        assertThat(get("/api/documents/" + doc, TestUsers.FRED).get("status").asString()).isEqualTo("PUBLISHED");
    }

    @Test
    void theOwnersManagerCanBeTheApprover() throws Exception {
        createWorkflow("manager-" + unique("m").toLowerCase(java.util.Locale.ROOT), "Manager",
                List.of(step("Manager", "OWNER_MANAGER", null, "ANY", null, null, null)));
        long doc = reviewableDocument(TestUsers.FRED, unique("Managed "));

        JsonNode review = read(submitReview(TestUsers.FRED, doc, lastKey).andExpect(status().isCreated()));

        assertThat(taskStatuses(review, 1)).containsOnlyKeys("dora"); // fred's manager
    }

    @Test
    void aReviewKeepsTheDefinitionVersionItStartedWith() throws Exception {
        String key = "pinned-" + unique("p").toLowerCase(java.util.Locale.ROOT);
        createWorkflow(key, "Pinned", List.of(step("Legal", "GROUP", "legal", "ANY", null, null, null)));
        long doc = reviewableDocument(TestUsers.FRED, unique("Pinned "));
        submitReview(TestUsers.FRED, doc, key).andExpect(status().isCreated());

        // Version 2 adds a director step; the running review must not change.
        performPut("/api/workflow-definitions/" + key, TestUsers.ALICE, Map.of("basedOnVersion", 1, "name", "Pinned v2",
                "steps", List.of(step("Legal", "GROUP", "legal", "ANY", null, null, null),
                        step("Director", "ROLE", "DIRECTOR", "ALL", null, null, null))))
                .andExpect(status().isOk());
        decide(TestUsers.LIAM, taskOn(TestUsers.LIAM, doc), "approve", null).andExpect(status().isOk());

        JsonNode done = reviewOf(TestUsers.FRED, doc).get("past").get(0);
        assertThat(done.get("status").asString()).isEqualTo("APPROVED");
        assertThat(done.get("workflowVersion").asInt()).isEqualTo(1);
        assertThat(done.get("steps")).hasSize(1);
    }

    @Test
    void ifApproversLeftMeanwhileTheStepGoesToItsEscalationApprovers() throws Exception {
        long doc = reviewableDocument(TestUsers.FRED, unique("Reassigned "));
        submitReview(TestUsers.FRED, doc, "policy-review").andExpect(status().isCreated());
        directory.leave("dora");
        directory.leave("victor"); // no DIRECTOR left when step 2 starts

        decide(TestUsers.LIAM, taskOn(TestUsers.LIAM, doc), "approve", null).andExpect(status().isOk());

        JsonNode review = reviewOf(TestUsers.FRED, doc).get("current");
        // policy-review escalates its director step to the ADMIN role: Alice decides alone.
        JsonNode step2 = review.get("steps").get(1);
        assertThat(step2.get("tasks")).singleElement().satisfies(t -> {
            assertThat(t.get("assignee").asString()).isEqualTo("alice");
            assertThat(t.get("kind").asString()).isEqualTo("ESCALATION");
        });
        assertThat(get("/api/documents/" + doc + "/history", TestUsers.FRED).valueStream()
                .map(e -> e.get("action").asString()).toList()).contains("STEP_REASSIGNED");
    }

    @Test
    void anotherTenantSeesNoReviewsOrTasks() throws Exception {
        long doc = reviewableDocument(TestUsers.FRED, unique("Acme only "));
        submitReview(TestUsers.FRED, doc, "policy-review").andExpect(status().isCreated());
        long liams = taskOn(TestUsers.LIAM, doc);

        performGet("/api/documents/" + doc + "/reviews", TestUsers.GWEN).andExpect(status().isNotFound());
        decide(TestUsers.GWEN, liams, "approve", null).andExpect(status().isNotFound());
        assertThat(get("/api/tasks", TestUsers.GARY).valueStream()
                .anyMatch(t -> t.get("documentId").asLong() == doc)).isFalse();
    }

    // ---- helpers ------------------------------------------------------------------------------------

    private String lastKey;

    static Map<String, Object> step(String name, String approverType, String approverValue, String mode, Integer quorum,
            String dueIn, Map<String, Object> escalateTo) {
        Map<String, Object> step = new java.util.LinkedHashMap<>();
        step.put("name", name);
        Map<String, Object> approvers = new java.util.LinkedHashMap<>();
        approvers.put("type", approverType);
        approvers.put("value", approverValue);
        step.put("approvers", approvers);
        step.put("mode", mode);
        step.put("quorum", quorum);
        step.put("dueIn", dueIn);
        step.put("escalateTo", escalateTo);
        return step;
    }

    private void createWorkflow(String key, String name, List<Map<String, Object>> steps) throws Exception {
        perform("/api/workflow-definitions", TestUsers.ALICE, Map.of("key", key, "name", name, "steps", steps))
                .andExpect(status().isCreated());
        lastKey = key;
    }

    private org.springframework.test.web.servlet.ResultActions delegate(TestUsers.User user, long taskId, String to) throws Exception {
        return perform("/api/tasks/" + taskId + "/delegate", user, Map.of("to", to, "comment", "Please take over"));
    }
}
