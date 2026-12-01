/**
 * The review engine: pure Java, no Spring, no database, no clock of its own.
 *
 * <p>Every operation is a function {@code (review state, event, now) -> (new review state, effects)}:
 * {@link com.docflow.workflow.engine.ReviewEngine} never performs I/O. It doesn't look up who is in the
 * "legal" group (the caller passes the approvers in), doesn't save anything (the caller persists the
 * returned state) and doesn't send email (it returns {@link com.docflow.workflow.engine.Effect}s such as
 * "task assigned" that the caller turns into notifications). That makes every rule testable with plain
 * JUnit and a fixed {@code Instant}: see {@code ReviewEngineTests}.
 *
 * <p>Sub-package of the workflow module, so Spring Modulith keeps it internal to that module.
 */
package com.docflow.workflow.engine;
