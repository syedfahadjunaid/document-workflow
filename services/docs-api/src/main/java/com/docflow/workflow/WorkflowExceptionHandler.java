package com.docflow.workflow;

import com.docflow.workflow.engine.WorkflowException;
import java.util.Locale;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * The review engine's refusals as RFC 9457 problems, with the same status-code rules as the rest
 * of the API: 404 for someone else's task (no details), 409 when the state forbids it, 422 when a
 * business rule says no. The {@code code} is the engine's, in lowercase (e.g. "task_not_pending").
 */
@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
class WorkflowExceptionHandler {

    @ExceptionHandler(WorkflowException.class)
    ProblemDetail workflow(WorkflowException e) {
        HttpStatus status = switch (e.code()) {
            case NOT_YOUR_TASK -> HttpStatus.NOT_FOUND;
            case REVIEW_FINISHED, TASK_NOT_PENDING, ALREADY_APPROVER, NOT_OVERDUE, WRONG_STEP -> HttpStatus.CONFLICT;
            case COMMENT_REQUIRED, SELF_APPROVAL, SAME_PERSON, NOT_ENOUGH_APPROVERS -> HttpStatus.UNPROCESSABLE_CONTENT;
        };
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, e.getMessage());
        problem.setProperty("code", e.code().name().toLowerCase(Locale.ROOT));
        return problem;
    }
}
