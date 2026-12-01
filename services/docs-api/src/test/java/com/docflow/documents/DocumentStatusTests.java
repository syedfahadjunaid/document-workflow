package com.docflow.documents;

import static com.docflow.documents.DocumentAction.ADD_VERSION;
import static com.docflow.documents.DocumentAction.ARCHIVE;
import static com.docflow.documents.DocumentAction.RENAME;
import static com.docflow.documents.DocumentAction.RESTORE;
import static com.docflow.documents.DocumentStatus.ARCHIVED;
import static com.docflow.documents.DocumentStatus.DRAFT;
import static com.docflow.documents.DocumentStatus.IN_REVIEW;
import static com.docflow.documents.DocumentStatus.PUBLISHED;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** The full transition table of the document state machine: every (status, action) pair. */
class DocumentStatusTests {

    @ParameterizedTest(name = "{0} + {1} -> {2}")
    @CsvSource(nullValues = "-", value = {
        "DRAFT,     ADD_VERSION, DRAFT",
        "DRAFT,     RENAME,      DRAFT",
        "DRAFT,     ARCHIVE,     ARCHIVED",
        "DRAFT,     RESTORE,     -",
        "DRAFT,     SUBMIT,      IN_REVIEW",
        "DRAFT,     PUBLISH,     -",
        "DRAFT,     SEND_BACK,   -",
        "IN_REVIEW, ADD_VERSION, -",
        "IN_REVIEW, RENAME,      -",
        "IN_REVIEW, ARCHIVE,     -",
        "IN_REVIEW, RESTORE,     -",
        "IN_REVIEW, SUBMIT,      -",
        "IN_REVIEW, PUBLISH,     PUBLISHED",
        "IN_REVIEW, SEND_BACK,   DRAFT",
        "PUBLISHED, ADD_VERSION, DRAFT",
        "PUBLISHED, RENAME,      PUBLISHED",
        "PUBLISHED, ARCHIVE,     ARCHIVED",
        "PUBLISHED, RESTORE,     -",
        "PUBLISHED, SUBMIT,      -",
        "PUBLISHED, PUBLISH,     -",
        "PUBLISHED, SEND_BACK,   -",
        "ARCHIVED,  ADD_VERSION, -",
        "ARCHIVED,  RENAME,      -",
        "ARCHIVED,  ARCHIVE,     -",
        "ARCHIVED,  RESTORE,     DRAFT",
        "ARCHIVED,  SUBMIT,      -",
        "ARCHIVED,  PUBLISH,     -",
        "ARCHIVED,  SEND_BACK,   -",
    })
    void transitions(DocumentStatus from, DocumentAction action, DocumentStatus to) {
        assertThat(from.after(action)).isEqualTo(Optional.ofNullable(to));
        assertThat(from.allows(action)).isEqualTo(to != null);
    }

    @ParameterizedTest
    @CsvSource({"ADD_VERSION", "RENAME", "ARCHIVE", "RESTORE", "SUBMIT"})
    void aDocumentUnderReviewIsFrozen(DocumentAction action) {
        // The plan's rule: uploading (or changing anything) while a review is running is refused.
        // Only the review itself ends it (PUBLISH or SEND_BACK).
        assertThat(IN_REVIEW.allows(action)).isFalse();
    }

    @Test
    void everyCombinationIsInTheTable() {
        assertThat(DocumentStatus.values().length * DocumentAction.values().length).isEqualTo(28);
    }

    @ParameterizedTest
    @CsvSource({"DRAFT", "PUBLISHED"})
    void anActiveDocumentCanBeArchivedAndComesBackAsADraft(DocumentStatus status) {
        DocumentStatus archived = status.after(ARCHIVE).orElseThrow();
        assertThat(archived).isEqualTo(ARCHIVED);
        assertThat(archived.after(RESTORE)).contains(DRAFT);
        assertThat(archived.allows(ADD_VERSION)).isFalse();
        assertThat(archived.allows(RENAME)).isFalse();
    }

    @Test
    void aNewVersionOfAPublishedDocumentIsADraftAgain() {
        assertThat(PUBLISHED.after(ADD_VERSION)).contains(DRAFT);
        assertThat(PUBLISHED.after(RENAME)).contains(PUBLISHED);
    }
}
