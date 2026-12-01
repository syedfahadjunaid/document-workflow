package com.docflow.folders;

import com.docflow.shared.Actor;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Instant;
import org.hibernate.annotations.TenantId;

/**
 * A folder in a tenant's tree. Documents live in folders, and folders carry the access lists
 * that decide who may see and change those documents.
 *
 * <p>The parent is fixed at creation (no moves yet): moving a folder would silently change who can
 * see everything under it, which deserves its own feature and audit trail.
 */
@Entity
@Table(name = "folders")
public class Folder {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Filled in by Hibernate from the current tenant; never set by hand. */
    @TenantId
    @Column(name = "tenant_id", nullable = false, updatable = false)
    private String tenantId;

    @Column(name = "parent_id", updatable = false)
    private Long parentId;

    @Column(nullable = false)
    private String name;

    @Column(name = "inherit_acl", nullable = false)
    private boolean inheritAcl;

    @Column(name = "created_by", nullable = false, updatable = false)
    private String createdBy;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_by", nullable = false)
    private String updatedBy;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    /** Optimistic locking: an UPDATE only succeeds if nobody else changed the row since it was read. */
    @Version
    private long version;

    protected Folder() {} // for JPA

    static Folder create(Long parentId, String name, Actor actor, Instant now) {
        Folder folder = new Folder();
        folder.parentId = parentId;
        folder.name = name;
        folder.inheritAcl = true;
        folder.createdBy = actor.username();
        folder.createdAt = now;
        folder.updatedBy = actor.username();
        folder.updatedAt = now;
        return folder;
    }

    void rename(String newName, Actor actor, Instant now) {
        this.name = newName;
        touch(actor, now);
    }

    /** Records an access-list change on the folder itself, so its version moves (stale editors get 409). */
    void accessListChanged(boolean inherit, Actor actor, Instant now) {
        this.inheritAcl = inherit;
        touch(actor, now);
    }

    private void touch(Actor actor, Instant now) {
        this.updatedBy = actor.username();
        this.updatedAt = now;
    }

    public Long getId() {
        return id;
    }

    public String getTenantId() {
        return tenantId;
    }

    public Long getParentId() {
        return parentId;
    }

    public String getName() {
        return name;
    }

    public boolean isInheritAcl() {
        return inheritAcl;
    }

    public long getVersion() {
        return version;
    }
}
