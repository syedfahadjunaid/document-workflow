package com.docflow.workflow.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.docflow.workflow.engine.Model.Result;
import com.docflow.workflow.engine.Model.Review;
import com.docflow.workflow.engine.Model.ReviewStatus;
import com.docflow.workflow.engine.Model.Step;
import com.docflow.workflow.engine.Model.StepMode;
import com.docflow.workflow.engine.Model.Task;
import com.docflow.workflow.engine.Model.TaskKind;
import com.docflow.workflow.engine.Model.TaskStatus;
import com.docflow.workflow.engine.WorkflowException.Code;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * The review engine's rules, without Spring, a database or a real clock: every step mode,
 * rejection, delegation, escalation and withdrawal. {@link #persist} plays the database's part
 * (it gives new tasks an id), so the tests read like a review would run.
 */
class ReviewEngineTests {

    private static final Instant T0 = Instant.parse("2026-11-24T09:00:00Z");
    private static final Set<String> AUTHOR = Set.of("fred");

    private final AtomicLong ids = new AtomicLong(100);

    private static Step step(int number, StepMode mode, int quorum) {
        return new Step(number, "Step " + number, mode, quorum, null);
    }

    /** Gives tasks the engine created (id null) an id, like inserting them would. */
    private Review persist(Result result) {
        Review review = result.review();
        List<Task> tasks = new ArrayList<>();
        for (Task t : review.tasks()) {
            tasks.add(t.id() != null ? t : new Task(ids.incrementAndGet(), t.step(), t.assignee(), t.kind(), t.status(),
                    t.delegatedFrom(), t.delegatedTo(), t.comment(), t.createdAt(), t.decidedAt()));
        }
        return new Review(review.status(), review.currentStep(), review.dueAt(), review.escalated(), tasks);
    }

    private Review started(ReviewEngine engine, String... approvers) {
        Result start = engine.start();
        assertThat(start.effects()).containsExactly(new Effect.ActivateStep(1));
        return persist(engine.activate(start.review(), 1, List.of(approvers), AUTHOR, TaskKind.REGULAR, T0));
    }

    private static long taskOf(Review review, String assignee) {
        return review.tasks().stream().filter(t -> t.assignee().equals(assignee) && t.status() == TaskStatus.PENDING)
                .findFirst().orElseThrow().id();
    }

    private static TaskStatus statusOf(Review review, String assignee) {
        return review.tasks().stream().filter(t -> t.assignee().equals(assignee)).reduce((a, b) -> b).orElseThrow().status();
    }

    // ---- ANY ------------------------------------------------------------------------------------

    @Test
    void anyTheFirstApprovalDecidesAndTheOtherTaskCloses() {
        ReviewEngine engine = new ReviewEngine(List.of(step(1, StepMode.ANY, 0), step(2, StepMode.ALL, 0)));
        Review review = started(engine, "liam", "lena");

        Result result = engine.decide(review, taskOf(review, "liam"), "liam", true, "Fine by legal", T0.plusSeconds(60));

        assertThat(result.effects()).containsExactly(new Effect.StepApproved(1), new Effect.ActivateStep(2));
        assertThat(statusOf(result.review(), "liam")).isEqualTo(TaskStatus.APPROVED);
        assertThat(statusOf(result.review(), "lena")).isEqualTo(TaskStatus.CLOSED);
        assertThat(result.review().status()).isEqualTo(ReviewStatus.IN_PROGRESS);
    }

    @Test
    void anyTheFirstRejectionDecidesToo() {
        ReviewEngine engine = new ReviewEngine(List.of(step(1, StepMode.ANY, 0)));
        Review review = started(engine, "liam", "lena");

        Result result = engine.decide(review, taskOf(review, "lena"), "lena", false, "Clause 4 is unenforceable", T0);

        assertThat(result.review().status()).isEqualTo(ReviewStatus.REJECTED);
        assertThat(result.effects()).containsExactly(new Effect.ReviewRejected("lena", "Clause 4 is unenforceable", 1));
        assertThat(statusOf(result.review(), "liam")).isEqualTo(TaskStatus.CLOSED);
    }

    // ---- ALL ------------------------------------------------------------------------------------

    @Test
    void allEveryoneMustApprove() {
        ReviewEngine engine = new ReviewEngine(List.of(step(1, StepMode.ALL, 0)));
        Review review = started(engine, "liam", "lena", "dora");

        Review afterOne = persist(engine.decide(review, taskOf(review, "liam"), "liam", true, null, T0));
        assertThat(afterOne.status()).isEqualTo(ReviewStatus.IN_PROGRESS);
        Review afterTwo = persist(engine.decide(afterOne, taskOf(afterOne, "lena"), "lena", true, null, T0));
        assertThat(afterTwo.status()).isEqualTo(ReviewStatus.IN_PROGRESS);
        Result last = engine.decide(afterTwo, taskOf(afterTwo, "dora"), "dora", true, null, T0);

        assertThat(last.review().status()).isEqualTo(ReviewStatus.APPROVED);
        assertThat(last.effects()).containsExactly(new Effect.StepApproved(1), new Effect.ReviewApproved("dora"));
    }

    @Test
    void allOneRejectionRejects() {
        ReviewEngine engine = new ReviewEngine(List.of(step(1, StepMode.ALL, 0)));
        Review review = persist(engine.decide(started(engine, "liam", "lena"), 101, "liam", true, null, T0));

        Result result = engine.decide(review, taskOf(review, "lena"), "lena", false, "No", T0);

        assertThat(result.review().status()).isEqualTo(ReviewStatus.REJECTED);
    }

    // ---- QUORUM ---------------------------------------------------------------------------------

    @Test
    void quorumApprovedOnceEnoughApprove() {
        ReviewEngine engine = new ReviewEngine(List.of(step(1, StepMode.QUORUM, 2)));
        Review review = started(engine, "a1", "a2", "a3");

        Review one = persist(engine.decide(review, taskOf(review, "a1"), "a1", true, null, T0));
        assertThat(one.status()).isEqualTo(ReviewStatus.IN_PROGRESS);
        Result two = engine.decide(one, taskOf(one, "a3"), "a3", true, null, T0);

        assertThat(two.review().status()).isEqualTo(ReviewStatus.APPROVED);
        assertThat(statusOf(two.review(), "a2")).isEqualTo(TaskStatus.CLOSED);
    }

    @Test
    void quorumRejectedOnlyWhenItCanNoLongerBeReached() {
        ReviewEngine engine = new ReviewEngine(List.of(step(1, StepMode.QUORUM, 2)));
        Review review = started(engine, "a1", "a2", "a3");

        Review oneNo = persist(engine.decide(review, taskOf(review, "a1"), "a1", false, "No", T0));
        assertThat(oneNo.status()).as("2 of the remaining 2 can still approve").isEqualTo(ReviewStatus.IN_PROGRESS);
        Result twoNo = engine.decide(oneNo, taskOf(oneNo, "a2"), "a2", false, "No either", T0);

        assertThat(twoNo.review().status()).isEqualTo(ReviewStatus.REJECTED);
        assertThat(twoNo.effects()).containsExactly(new Effect.ReviewRejected("a2", "No either", 1));
    }

    @Test
    void aStepNeedsEnoughApproversOtherThanTheAuthor() {
        ReviewEngine engine = new ReviewEngine(List.of(step(1, StepMode.QUORUM, 2)));
        Review fresh = engine.start().review();

        assertThatThrownBy(() -> engine.activate(fresh, 1, List.of("fred", "liam"), AUTHOR, TaskKind.REGULAR, T0))
                .isInstanceOfSatisfying(WorkflowException.class, e -> assertThat(e.code()).isEqualTo(Code.NOT_ENOUGH_APPROVERS));
        assertThatThrownBy(() -> engine.activate(fresh, 1, List.of(), AUTHOR, TaskKind.REGULAR, T0))
                .isInstanceOf(WorkflowException.class);
    }

    @Test
    void theAuthorNeverGetsATaskEvenWhenTheRuleIncludesThem() {
        ReviewEngine engine = new ReviewEngine(List.of(step(1, StepMode.ALL, 0)));
        Review review = started(engine, "fred", "liam", "liam");

        assertThat(review.tasks()).extracting(Task::assignee).containsExactly("liam");
    }

    // ---- multi-step -----------------------------------------------------------------------------

    @Test
    void stepsRunInOrderAndTheLastApprovalApprovesTheReview() {
        ReviewEngine engine = new ReviewEngine(List.of(step(1, StepMode.ANY, 0), step(2, StepMode.ANY, 0)));
        Review review = started(engine, "liam", "lena");
        Review afterLegal = persist(engine.decide(review, taskOf(review, "liam"), "liam", true, null, T0));

        assertThatThrownBy(() -> engine.activate(afterLegal, 3, List.of("dora"), AUTHOR, TaskKind.REGULAR, T0))
                .isInstanceOfSatisfying(WorkflowException.class, e -> assertThat(e.code()).isEqualTo(Code.WRONG_STEP));
        Review director = persist(engine.activate(afterLegal, 2, List.of("dora"), AUTHOR, TaskKind.REGULAR, T0));
        assertThat(director.currentStep()).isEqualTo(2);
        Result done = engine.decide(director, taskOf(director, "dora"), "dora", true, null, T0);

        assertThat(done.review().status()).isEqualTo(ReviewStatus.APPROVED);
        assertThat(done.effects()).contains(new Effect.ReviewApproved("dora"));
    }

    // ---- who may decide -------------------------------------------------------------------------

    @Test
    void onlyTheAssigneeDecidesAndOnlyOnce() {
        ReviewEngine engine = new ReviewEngine(List.of(step(1, StepMode.ALL, 0)));
        Review review = started(engine, "liam", "lena");
        long liams = taskOf(review, "liam");

        assertThatThrownBy(() -> engine.decide(review, liams, "lena", true, null, T0))
                .isInstanceOfSatisfying(WorkflowException.class, e -> assertThat(e.code()).isEqualTo(Code.NOT_YOUR_TASK));
        Review decided = persist(engine.decide(review, liams, "liam", true, null, T0));
        assertThatThrownBy(() -> engine.decide(decided, liams, "liam", false, "changed my mind", T0))
                .isInstanceOfSatisfying(WorkflowException.class, e -> assertThat(e.code()).isEqualTo(Code.TASK_NOT_PENDING));
    }

    @Test
    void aRejectionNeedsAComment() {
        ReviewEngine engine = new ReviewEngine(List.of(step(1, StepMode.ANY, 0)));
        Review review = started(engine, "liam");

        assertThatThrownBy(() -> engine.decide(review, taskOf(review, "liam"), "liam", false, "  ", T0))
                .isInstanceOfSatisfying(WorkflowException.class, e -> assertThat(e.code()).isEqualTo(Code.COMMENT_REQUIRED));
    }

    @Test
    void aFinishedReviewTakesNoMoreDecisions() {
        ReviewEngine engine = new ReviewEngine(List.of(step(1, StepMode.ANY, 0)));
        Review review = started(engine, "liam");
        Review withdrawn = persist(engine.withdraw(review, "fred", T0));

        assertThat(withdrawn.status()).isEqualTo(ReviewStatus.CANCELLED);
        assertThat(statusOf(withdrawn, "liam")).isEqualTo(TaskStatus.CLOSED);
        assertThatThrownBy(() -> engine.decide(withdrawn, 101, "liam", true, null, T0))
                .isInstanceOfSatisfying(WorkflowException.class, e -> assertThat(e.code()).isEqualTo(Code.REVIEW_FINISHED));
    }

    // ---- delegation -----------------------------------------------------------------------------

    @Test
    void aDelegateDecidesInThePlaceOfTheOriginalApprover() {
        ReviewEngine engine = new ReviewEngine(List.of(step(1, StepMode.ALL, 0)));
        Review review = started(engine, "liam", "lena");

        Result handed = engine.delegate(review, taskOf(review, "liam"), "liam", "audrey", "On holiday", AUTHOR, T0);
        assertThat(handed.effects()).containsExactly(new Effect.TaskAssigned("audrey", 1, TaskKind.DELEGATED));
        Review delegated = persist(handed);
        Task original = delegated.tasks().stream().filter(t -> t.assignee().equals("liam")).findFirst().orElseThrow();
        assertThat(original.status()).isEqualTo(TaskStatus.DELEGATED);
        assertThat(original.delegatedTo()).isEqualTo("audrey");

        Review oneApproval = persist(engine.decide(delegated, taskOf(delegated, "audrey"), "audrey", true, null, T0));
        assertThat(oneApproval.status()).as("ALL still waits for lena; liam's seat is now audrey's").isEqualTo(ReviewStatus.IN_PROGRESS);
        Result both = engine.decide(oneApproval, taskOf(oneApproval, "lena"), "lena", true, null, T0);
        assertThat(both.review().status()).isEqualTo(ReviewStatus.APPROVED);
    }

    @Test
    void delegationCantGoToTheAuthorTheSamePersonOrSomeoneAlreadyDeciding() {
        ReviewEngine engine = new ReviewEngine(List.of(step(1, StepMode.ANY, 0)));
        Review review = started(engine, "liam", "lena");
        long liams = taskOf(review, "liam");

        assertThatThrownBy(() -> engine.delegate(review, liams, "liam", "fred", null, AUTHOR, T0))
                .isInstanceOfSatisfying(WorkflowException.class, e -> assertThat(e.code()).isEqualTo(Code.SELF_APPROVAL));
        assertThatThrownBy(() -> engine.delegate(review, liams, "liam", "liam", null, AUTHOR, T0))
                .isInstanceOfSatisfying(WorkflowException.class, e -> assertThat(e.code()).isEqualTo(Code.SAME_PERSON));
        assertThatThrownBy(() -> engine.delegate(review, liams, "liam", "lena", null, AUTHOR, T0))
                .isInstanceOfSatisfying(WorkflowException.class, e -> assertThat(e.code()).isEqualTo(Code.ALREADY_APPROVER));
    }

    // ---- escalation -----------------------------------------------------------------------------

    @Test
    void anOverdueStepIsEscalatedAndTheEscalationApproverDecidesAlone() {
        Step director = new Step(1, "Director", StepMode.ALL, 0, Duration.ofHours(48));
        ReviewEngine engine = new ReviewEngine(List.of(director));
        Review review = started(engine, "dora", "dan");
        assertThat(review.dueAt()).isEqualTo(T0.plus(Duration.ofHours(48)));

        assertThatThrownBy(() -> engine.escalate(review, List.of("alice"), AUTHOR, T0.plus(Duration.ofHours(47))))
                .isInstanceOfSatisfying(WorkflowException.class, e -> assertThat(e.code()).isEqualTo(Code.NOT_OVERDUE));
        Result escalated = engine.escalate(review, List.of("alice"), AUTHOR, T0.plus(Duration.ofHours(49)));

        assertThat(escalated.effects()).containsExactly(
                new Effect.StepEscalated(1, List.of("dora", "dan"), List.of("alice")),
                new Effect.TaskAssigned("alice", 1, TaskKind.ESCALATION));
        Review late = persist(escalated);
        assertThat(late.escalated()).isTrue();
        assertThat(statusOf(late, "dora")).isEqualTo(TaskStatus.EXPIRED);
        assertThatThrownBy(() -> engine.escalate(late, List.of("alice"), AUTHOR, T0.plus(Duration.ofHours(50))))
                .as("only once").isInstanceOf(WorkflowException.class);

        // ALL would need dora and dan; the one escalation decision is enough.
        Result decided = engine.decide(late, taskOf(late, "alice"), "alice", true, "Approved in their absence",
                T0.plus(Duration.ofHours(50)));
        assertThat(decided.review().status()).isEqualTo(ReviewStatus.APPROVED);
    }

    @Test
    void aStepWithoutADeadlineIsNeverOverdue() {
        ReviewEngine engine = new ReviewEngine(List.of(step(1, StepMode.ANY, 0)));
        Review review = started(engine, "liam");

        assertThat(review.dueAt()).isNull();
        assertThatThrownBy(() -> engine.escalate(review, List.of("alice"), AUTHOR, T0.plus(Duration.ofDays(365))))
                .isInstanceOfSatisfying(WorkflowException.class, e -> assertThat(e.code()).isEqualTo(Code.NOT_OVERDUE));
    }

    @Test
    void stepsAreNumberedFromOne() {
        assertThatThrownBy(() -> new ReviewEngine(List.of(step(2, StepMode.ANY, 0)))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ReviewEngine(List.of())).isInstanceOf(IllegalArgumentException.class);
    }
}
