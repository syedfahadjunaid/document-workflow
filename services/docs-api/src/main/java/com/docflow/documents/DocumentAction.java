package com.docflow.documents;

import java.util.Locale;
import java.util.Optional;

/**
 * Everything that can happen to a document's status. Adding one makes the compiler point at every
 * {@code switch} in {@link DocumentStatus} that must decide what it does.
 */
public enum DocumentAction {
    /** A new version was uploaded. */
    ADD_VERSION,
    RENAME,
    /** Hide from the folder listing; versions stay downloadable and the history stays. */
    ARCHIVE,
    /** Bring an archived document back (as a draft). */
    RESTORE,
    /** Send the current version for review (the workflow module starts a review). */
    SUBMIT,
    /** Every review step approved: the reviewed version is published. */
    PUBLISH,
    /** The review was rejected or withdrawn: back to the author as a draft. */
    SEND_BACK;

    /** The lowercase name used in URLs and in {@code allowedActions}, e.g. "archive". */
    public String pathName() {
        return name().toLowerCase(Locale.ROOT);
    }

    /** The actions {@code POST /api/documents/{id}/actions/{action}} accepts; the others have their own endpoints. */
    static Optional<DocumentAction> fromPath(String path) {
        return switch (path) {
            case "archive" -> Optional.of(ARCHIVE);
            case "restore" -> Optional.of(RESTORE);
            default -> Optional.empty();
        };
    }
}
