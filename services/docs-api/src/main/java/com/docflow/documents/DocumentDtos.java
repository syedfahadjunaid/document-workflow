package com.docflow.documents;

import com.docflow.folders.Permission;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Request and response shapes of the document and upload API. */
final class DocumentDtos {

    private DocumentDtos() {}

    /**
     * Starts an upload: either a new document (folderId + title) or a new version of an existing
     * one (documentId + basedOnVersion). The file is described up front, and only that exact file
     * can be uploaded with the URL the answer contains.
     *
     * @param basedOnVersion the version number the uploader was looking at; if someone else has
     *                       uploaded a newer one since, the upload is refused (409 stale_version)
     * @param sha256         SHA-256 of the file's bytes, hex (the browser computes it with Web Crypto)
     */
    record StartUpload(
            Long folderId,
            @Size(max = 200) String title,
            Long documentId,
            Integer basedOnVersion,
            @NotBlank @Size(max = 255) String fileName,
            @NotBlank @Size(max = 200) String mimeType,
            @NotNull @Positive Long sizeBytes,
            @NotBlank @Pattern(regexp = "^[0-9a-fA-F]{64}$", message = "must be 64 hex characters") String sha256,
            @Size(max = 1000) String comment) {}

    /**
     * @param alreadyStored true when this tenant already has the exact same content: nothing to
     *                      upload, go straight to "complete"
     * @param uploadUrl     PUT the file's bytes here, with exactly {@code uploadHeaders} (they are
     *                      signed); null when {@code alreadyStored}
     */
    record StartedUpload(UUID uploadId, boolean alreadyStored, URI uploadUrl, Map<String, String> uploadHeaders,
            Instant expiresAt) {}

    /**
     * @param deletedAt when retention deleted this version's file (null: the file is there)
     * @param scan      what the virus scanner said about the file (null: no record)
     */
    record VersionView(int number, String fileName, String mimeType, long sizeBytes, String sha256, String comment,
            String createdBy, Instant createdAt, boolean current, Instant deletedAt, ScanView scan) {}

    /** @param status PENDING (stored before scanning, not scanned yet), CLEAN or INFECTED (quarantined) */
    record ScanView(String status, String signature, Instant scannedAt) {}

    record CurrentVersion(int number, String fileName, String mimeType, long sizeBytes, Instant createdAt) {}

    record DocumentSummary(long id, long folderId, String title, DocumentStatus status, String owner, Instant updatedAt,
            String updatedBy, CurrentVersion currentVersion) {}

    /**
     * A document as its page shows it.
     *
     * @param permission       the caller's permission on the document's folder
     * @param allowedActions   what the caller may do right now ("rename", "archive", "restore"):
     *                         status and permission combined, so the UI doesn't re-derive the rules
     * @param canUploadVersion whether the caller may upload a new version now
     * @param publishedVersionNumber the version the last approved review published, or null
     */
    record DocumentDetail(long id, long folderId, String title, DocumentStatus status, String owner, String createdBy,
            Instant createdAt, String updatedBy, Instant updatedAt, long version, Permission permission,
            List<String> allowedActions, boolean canUploadVersion, int currentVersionNumber, Integer publishedVersionNumber,
            List<VersionView> versions) {}

    record RenameDocument(@NotBlank @Size(max = 200) String title, @NotNull Long version) {}

    /** The document version (optimistic locking) the caller saw before acting. */
    record ActionRequest(@NotNull Long version) {}

    record DownloadUrl(URI url, Instant expiresAt) {}
}
