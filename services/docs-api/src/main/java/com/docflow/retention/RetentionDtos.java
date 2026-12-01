package com.docflow.retention;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;

/** Retention policies, legal holds and runs, over HTTP. */
final class RetentionDtos {

    private RetentionDtos() {}

    /**
     * A retention policy.
     *
     * @param folderId         the folder it is set on (for an inherited policy: an ancestor)
     * @param keepReplacedDays a replaced version's file is deleted this many days after it was replaced
     */
    record PolicyView(long folderId, String folderName, int keepReplacedDays, String updatedBy, Instant updatedAt) {}

    /** @param target FOLDER (covers everything in it and below it) or DOCUMENT */
    record HoldView(long id, String target, Long folderId, Long documentId, String targetName, String reason, String placedBy,
            Instant placedAt, String releasedBy, Instant releasedAt, String releaseReason) {}

    /**
     * A folder's retention.
     *
     * @param own       the policy set on this folder, or null
     * @param effective the policy that applies here: its own, or the nearest ancestor's (null: none, files are kept)
     * @param holds     active legal holds on this folder or above it
     */
    record FolderRetention(long folderId, PolicyView own, PolicyView effective, List<HoldView> holds) {}

    /** A replaced version's file and when retention will delete it (null: no policy applies). */
    record ScheduledDeletion(int versionNumber, Instant replacedAt, Instant deleteAfter) {}

    /**
     * A document's retention.
     *
     * @param holds     active legal holds covering it (on it, or on its folder or above): while there
     *                  are any, nothing of it is deleted
     * @param scheduled its replaced versions whose files are still there
     */
    record DocumentRetention(long documentId, PolicyView effective, List<HoldView> holds, List<ScheduledDeletion> scheduled) {}

    record SetPolicy(@NotNull @Min(0) @Max(36500) Integer keepReplacedDays) {}

    /** Exactly one of folderId and documentId. */
    record PlaceHold(Long folderId, Long documentId, @NotBlank @Size(max = 500) String reason) {}

    record ReleaseHold(@NotBlank @Size(max = 500) String reason) {}

    /**
     * @param versionsDeleted replaced versions whose files were deleted
     * @param filesRemoved    stored files removed from object storage (fewer if versions shared a file)
     */
    record RunResult(int versionsDeleted, int filesRemoved) {}
}
