package com.docflow.documents;

import com.docflow.shared.Actor;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;
import org.hibernate.annotations.Immutable;
import org.hibernate.annotations.TenantId;

/**
 * One version of a document: an immutable record pointing at a blob by its SHA-256.
 *
 * <p>Immutable three times over: {@link Immutable} (Hibernate never issues an UPDATE), a trigger
 * that refuses UPDATE and DELETE, and no UPDATE/DELETE privilege for the app's login. A "change"
 * is always a new version with the next number.
 */
@Entity
@Immutable
@Table(name = "document_versions")
public class DocumentVersion {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @TenantId
    @Column(name = "tenant_id", nullable = false, updatable = false)
    private String tenantId;

    public String getTenantId() {
        return tenantId;
    }

    @Column(name = "document_id", nullable = false)
    private long documentId;

    @Column(nullable = false)
    private int number;

    @Column(name = "blob_sha256", nullable = false)
    private String blobSha256;

    @Column(name = "size_bytes", nullable = false)
    private long sizeBytes;

    @Column(name = "mime_type", nullable = false)
    private String mimeType;

    @Column(name = "file_name", nullable = false)
    private String fileName;

    private String comment;

    @Column(name = "upload_id", nullable = false)
    private UUID uploadId;

    @Column(name = "created_by", nullable = false)
    private String createdBy;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    protected DocumentVersion() {} // for JPA

    static DocumentVersion of(long documentId, int number, Upload upload, Actor actor, Instant now) {
        DocumentVersion version = new DocumentVersion();
        version.documentId = documentId;
        version.number = number;
        version.blobSha256 = upload.getSha256();
        version.sizeBytes = upload.getSizeBytes();
        version.mimeType = upload.getMimeType();
        version.fileName = upload.getFileName();
        version.comment = upload.getComment();
        version.uploadId = upload.getId();
        version.createdBy = actor.username();
        version.createdAt = now;
        return version;
    }

    public Long getId() {
        return id;
    }

    public long getDocumentId() {
        return documentId;
    }

    public int getNumber() {
        return number;
    }

    public String getBlobSha256() {
        return blobSha256;
    }

    public long getSizeBytes() {
        return sizeBytes;
    }

    public String getMimeType() {
        return mimeType;
    }

    public String getFileName() {
        return fileName;
    }

    public String getComment() {
        return comment;
    }

    public UUID getUploadId() {
        return uploadId;
    }

    public String getCreatedBy() {
        return createdBy;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
