package com.docflow.documents;

import com.docflow.shared.Actor;
import com.docflow.shared.Errors;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Instant;
import org.hibernate.annotations.TenantId;

/**
 * A document: a title in a folder, with a status and a list of immutable versions. The file
 * contents belong to the versions; the document only points at its current one.
 *
 * <p>Status changes go through {@link #apply}, which asks {@link DocumentStatus} whether the move
 * is legal. Columns that never change (folder, owner, creation) are {@code updatable = false},
 * matching the column-level UPDATE grants in V1__schema.sql.
 */
@Entity
@Table(name = "documents")
public class Document {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @TenantId
    @Column(name = "tenant_id", nullable = false, updatable = false)
    private String tenantId;

    public String getTenantId() {
        return tenantId;
    }

    @Column(name = "folder_id", nullable = false, updatable = false)
    private long folderId;

    @Column(nullable = false)
    private String title;

    @Column(nullable = false, updatable = false)
    private String owner;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private DocumentStatus status;

    @Column(name = "current_version_id")
    private Long currentVersionId;

    /** The version the last approved review published; null until one was. */
    @Column(name = "published_version_id")
    private Long publishedVersionId;

    @Column(name = "created_by", nullable = false, updatable = false)
    private String createdBy;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_by", nullable = false)
    private String updatedBy;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Version
    private long version;

    protected Document() {} // for JPA

    /** A new draft. It gets its first version in the same transaction (a database rule checks that at commit). */
    static Document create(long folderId, String title, Actor actor, Instant now) {
        Document document = new Document();
        document.folderId = folderId;
        document.title = title;
        document.owner = actor.username();
        document.status = DocumentStatus.DRAFT;
        document.createdBy = actor.username();
        document.createdAt = now;
        document.updatedBy = actor.username();
        document.updatedAt = now;
        return document;
    }

    /**
     * Moves to the status {@code action} leads to.
     *
     * @throws Errors.InvalidTransitionException (409) if the current status doesn't allow it
     */
    void apply(DocumentAction action, Actor actor, Instant now) {
        this.status = status.after(action)
                .orElseThrow(() -> new Errors.InvalidTransitionException("document", status, action.pathName().replace('_', ' ')));
        this.updatedBy = actor.username();
        this.updatedAt = now;
    }

    void addVersion(long versionId, Actor actor, Instant now) {
        apply(DocumentAction.ADD_VERSION, actor, now);
        this.currentVersionId = versionId;
    }

    void rename(String newTitle, Actor actor, Instant now) {
        apply(DocumentAction.RENAME, actor, now);
        this.title = newTitle;
    }

    /** A review approved {@code versionId} (the current version: it couldn't change during the review). */
    void publish(long versionId, Actor actor, Instant now) {
        apply(DocumentAction.PUBLISH, actor, now);
        this.publishedVersionId = versionId;
    }

    public Long getId() {
        return id;
    }

    public long getFolderId() {
        return folderId;
    }

    public String getTitle() {
        return title;
    }

    public String getOwner() {
        return owner;
    }

    public DocumentStatus getStatus() {
        return status;
    }

    public Long getCurrentVersionId() {
        return currentVersionId;
    }

    public Long getPublishedVersionId() {
        return publishedVersionId;
    }

    public String getCreatedBy() {
        return createdBy;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public String getUpdatedBy() {
        return updatedBy;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public long getVersion() {
        return version;
    }
}
