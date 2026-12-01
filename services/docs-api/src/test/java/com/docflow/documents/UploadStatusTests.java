package com.docflow.documents;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.EnumSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** The upload state machine: which moves are legal, and which states are final. */
class UploadStatusTests {

    @Test
    void legalMoves() {
        assertThat(allowedFrom(UploadStatus.PENDING)).containsExactlyInAnyOrder(UploadStatus.VERIFYING, UploadStatus.EXPIRED);
        assertThat(allowedFrom(UploadStatus.VERIFYING)).containsExactlyInAnyOrder(
                UploadStatus.COMPLETED, UploadStatus.REJECTED, UploadStatus.EXPIRED, UploadStatus.PENDING);
        assertThat(allowedFrom(UploadStatus.COMPLETED)).isEmpty();
        assertThat(allowedFrom(UploadStatus.REJECTED)).isEmpty();
        assertThat(allowedFrom(UploadStatus.EXPIRED)).isEmpty();
    }

    @Test
    void finishedStatesAreExactlyTheOnesWithoutAWayOut() {
        for (UploadStatus status : UploadStatus.values()) {
            assertThat(status.isFinished()).as(status.name()).isEqualTo(allowedFrom(status).isEmpty());
        }
    }

    private static Set<UploadStatus> allowedFrom(UploadStatus from) {
        Set<UploadStatus> allowed = EnumSet.noneOf(UploadStatus.class);
        for (UploadStatus to : UploadStatus.values()) {
            if (from.canMoveTo(to)) {
                allowed.add(to);
            }
        }
        return allowed;
    }
}
