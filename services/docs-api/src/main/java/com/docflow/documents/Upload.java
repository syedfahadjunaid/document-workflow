package com.docflow.documents;

import com.docflow.shared.Actor;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Instant;
import java.util.UUID;
import org.hibernate.annotations.TenantId;

/**
 * An upload in flight: the API handed out a signed URL for one exact file (name, type, size and
 * SHA-256), and the file becomes a version only after the API has checked what arrived.
 *
 * <p>Either a new document ({@code folderId} + {@code title}) or a new version of an existing one
 * ({@code documentId} + {@code basedOnVersion}, the version number the uploader was looking at).
 */
@Entity
@Table(name = "uploads")
public class Upload {

    @Id
    private UUID id;

    @TenantId
    @Column(name = "tenant_id", nullable = false, updatable = false)
    private String tenantId;

    @Column(name = "folder_id", nullable = false, updatable = false)
    private long folderId;

    @Column(name = "document_id", updatable = false)
    private Long documentId;

    @Column(name = "based_on_version", updatable = false)
    private Integer basedOnVersion;

    @Column(updatable = false)
    private String title;

    @Column(name = "file_name", nullable = false, updatable = false)
    private String fileName;

    @Column(name = "mime_type", nullable = false, updatable = false)
    private String mimeType;

    @Column(name = "size_bytes", nullable = false, updatable = false)
    private long sizeBytes;

    @Column(nullable = false, updatable = false)
    private String sha256;

    @Column(updatable = false)
    private String comment;

    /** Where the browser uploads to; null when this tenant already stores the exact same content. */
    @Column(name = "staging_key", updatable = false)
    private String stagingKey;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private UploadStatus status;

    @Column(name = "failure_code")
    private String failureCode;

    @Column(name = "created_by", nullable = false, updatable = false)
    private String createdBy;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "expires_at", nullable = false, updatable = false)
    private Instant expiresAt;

    @Column(name = "finished_at")
    private Instant finishedAt;

    @Version
    private long version;

    protected Upload() {} // for JPA

    /** The file the uploader declared, before anything is stored. */
    record DeclaredFile(String fileName, String mimeType, long sizeBytes, String sha256, String comment) {}

    static Upload forNewDocument(UUID id, long folderId, String title, DeclaredFile file, String stagingKey, Actor actor,
            Instant now, Instant expiresAt) {
        Upload upload = start(id, folderId, file, stagingKey, actor, now, expiresAt);
        upload.title = title;
        return upload;
    }

    static Upload forNewVersion(UUID id, Document document, int basedOnVersion, DeclaredFile file, String stagingKey,
            Actor actor, Instant now, Instant expiresAt) {
        Upload upload = start(id, document.getFolderId(), file, stagingKey, actor, now, expiresAt);
        upload.documentId = document.getId();
        upload.basedOnVersion = basedOnVersion;
        return upload;
    }

    private static Upload start(UUID id, long folderId, DeclaredFile file, String stagingKey, Actor actor, Instant now,
            Instant expiresAt) {
        Upload upload = new Upload();
        upload.id = id;
        upload.folderId = folderId;
        upload.fileName = file.fileName();
        upload.mimeType = file.mimeType();
        upload.sizeBytes = file.sizeBytes();
        upload.sha256 = file.sha256();
        upload.comment = file.comment();
        upload.stagingKey = stagingKey;
        upload.status = UploadStatus.PENDING;
        upload.createdBy = actor.username();
        upload.createdAt = now;
        upload.expiresAt = expiresAt;
        return upload;
    }

    /** @param failureCode why, for REJECTED; null otherwise */
    void moveTo(UploadStatus next, Instant now, String failureCode) {
        if (!status.canMoveTo(next)) {
            throw new IllegalStateException("Upload " + id + " can't go from " + status + " to " + next);
        }
        this.status = next;
        this.failureCode = next == UploadStatus.REJECTED ? failureCode : null;
        this.finishedAt = next.isFinished() ? now : null;
    }

    boolean isNewDocument() {
        return documentId == null;
    }

    public UUID getId() {
        return id;
    }

    public long getFolderId() {
        return folderId;
    }

    public Long getDocumentId() {
        return documentId;
    }

    public Integer getBasedOnVersion() {
        return basedOnVersion;
    }

    public String getTitle() {
        return title;
    }

    public String getFileName() {
        return fileName;
    }

    public String getMimeType() {
        return mimeType;
    }

    public long getSizeBytes() {
        return sizeBytes;
    }

    public String getSha256() {
        return sha256;
    }

    public String getComment() {
        return comment;
    }

    public String getStagingKey() {
        return stagingKey;
    }

    public UploadStatus getStatus() {
        return status;
    }

    public String getFailureCode() {
        return failureCode;
    }

    public String getCreatedBy() {
        return createdBy;
    }

    public Instant getExpiresAt() {
        return expiresAt;
    }
}
