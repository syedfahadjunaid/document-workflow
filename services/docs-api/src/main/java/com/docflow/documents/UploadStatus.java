package com.docflow.documents;

/**
 * An upload's lifecycle (mirrors the CHECK constraint on {@code uploads.status}).
 *
 * <pre>
 * PENDING ----complete----> VERIFYING ---(bytes and hash match, version recorded)---> COMPLETED
 *    ^                          |  \
 *    +--(file not there yet)----+   +---(wrong size/hash, stale, not allowed)------> REJECTED
 * PENDING / VERIFYING ---(past expiry; cleanup job)----------------------------------> EXPIRED
 * </pre>
 *
 * VERIFYING is a claim: it is committed before the slow part (reading the file back from storage),
 * so a second "complete" for the same upload is told 409 instead of verifying it twice.
 */
public enum UploadStatus {
    PENDING,
    VERIFYING,
    COMPLETED,
    REJECTED,
    EXPIRED;

    public boolean canMoveTo(UploadStatus next) {
        return switch (this) {
            case PENDING -> next == VERIFYING || next == EXPIRED;
            case VERIFYING -> next == COMPLETED || next == REJECTED || next == EXPIRED || next == PENDING;
            case COMPLETED, REJECTED, EXPIRED -> false; // final
        };
    }

    public boolean isFinished() {
        return switch (this) {
            case PENDING, VERIFYING -> false;
            case COMPLETED, REJECTED, EXPIRED -> true;
        };
    }
}
