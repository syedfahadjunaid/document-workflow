package com.docflow.documents;

import java.util.Optional;

/**
 * A document's lifecycle, as an explicit state machine (mirrors the CHECK constraint on
 * {@code documents.status}).
 *
 * <pre>
 *            ADD_VERSION, RENAME
 *               +------+
 *               v      |
 *  (new) ---> DRAFT ---+---ARCHIVE---> ARCHIVED ---RESTORE---> DRAFT
 *              |  ^                       ^
 *       SUBMIT |  | SEND_BACK (rejected   | ARCHIVE
 *              v  |  or withdrawn)        |
 *           IN_REVIEW ---PUBLISH-----> PUBLISHED ---ADD_VERSION---> DRAFT
 * </pre>
 *
 * <p>Every transition is written as an exhaustive {@code switch} over both enums, with no
 * {@code default}: add a status or an action and the code doesn't compile until each combination
 * is decided. "What is legal" lives here; "who may" (folder permissions) lives in the services.
 */
public enum DocumentStatus {
    /** Being written: new versions can be uploaded. */
    DRAFT,
    /** Under review: frozen, so reviewers approve exactly what they read. */
    IN_REVIEW,
    /** Every review step approved; its reviewed version is the published one. */
    PUBLISHED,
    /** Hidden from folder listings; still downloadable, history kept. */
    ARCHIVED;

    /** The status after {@code action}, or empty if the action isn't allowed in this status. */
    public Optional<DocumentStatus> after(DocumentAction action) {
        DocumentStatus next = switch (this) {
            case DRAFT -> switch (action) {
                case ADD_VERSION, RENAME -> DRAFT;
                case ARCHIVE -> ARCHIVED;
                case SUBMIT -> IN_REVIEW;
                case RESTORE, PUBLISH, SEND_BACK -> null;
            };
            // Frozen while reviewers look at it: a new version would change what they approve
            // (the plan's rule: an upload during review is refused with 409). Only the review ends it.
            case IN_REVIEW -> switch (action) {
                case PUBLISH -> PUBLISHED;
                case SEND_BACK -> DRAFT;
                case ADD_VERSION, RENAME, ARCHIVE, RESTORE, SUBMIT -> null;
            };
            case PUBLISHED -> switch (action) {
                // A new version is a new draft: it needs its own review before it is published.
                case ADD_VERSION -> DRAFT;
                case RENAME -> PUBLISHED;
                case ARCHIVE -> ARCHIVED;
                // Nothing new to review: upload a new version first.
                case RESTORE, SUBMIT, PUBLISH, SEND_BACK -> null;
            };
            // Restored documents come back as drafts: whatever they were before, they need a fresh look.
            case ARCHIVED -> switch (action) {
                case RESTORE -> DRAFT;
                case ADD_VERSION, RENAME, ARCHIVE, SUBMIT, PUBLISH, SEND_BACK -> null;
            };
        };
        return Optional.ofNullable(next);
    }

    public boolean allows(DocumentAction action) {
        return after(action).isPresent();
    }
}
