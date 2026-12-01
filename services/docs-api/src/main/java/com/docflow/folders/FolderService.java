package com.docflow.folders;

import com.docflow.audit.AuditEntity;
import com.docflow.audit.AuditTrail;
import com.docflow.folders.FolderDtos.AclEntry;
import com.docflow.folders.FolderDtos.AclUpdate;
import com.docflow.folders.FolderDtos.AclView;
import com.docflow.folders.FolderDtos.FolderTree;
import com.docflow.folders.FolderDtos.FolderView;
import com.docflow.folders.FolderDtos.InheritedEntry;
import com.docflow.shared.Actor;
import com.docflow.shared.Errors;
import com.docflow.shared.Role;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.Clock;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The folder tree and its access lists. Every method checks the caller's permission through
 * {@link FolderAccess} first, and every change writes an audit event in the same transaction.
 */
@Service
@Transactional(readOnly = true)
public class FolderService {

    private final FolderRepository folders;
    private final FolderAccess access;
    private final AuditTrail audit;
    private final JdbcClient jdbc;
    private final Clock clock;

    FolderService(FolderRepository folders, FolderAccess access, AuditTrail audit, JdbcClient jdbc, Clock clock) {
        this.folders = folders;
        this.access = access;
        this.audit = audit;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /** The folders the caller can see, sorted by name; the client builds the tree from parent ids. */
    public FolderTree tree(Actor actor) {
        Map<Long, Permission> visible = access.visibleFolders(actor);
        List<FolderView> views = folders.findAllById(visible.keySet()).stream()
                .sorted(Comparator.comparing((Folder f) -> f.getName().toLowerCase(Locale.ROOT)))
                .map(f -> new FolderView(f.getId(),
                        f.getParentId() != null && visible.containsKey(f.getParentId()) ? f.getParentId() : null,
                        f.getName(), f.isInheritAcl(), visible.get(f.getId()), f.getVersion()))
                .toList();
        return new FolderTree(actor.has(Role.ADMIN), views);
    }

    /** One folder, for breadcrumbs and the folder page (404 if the caller can't see it). */
    public FolderView folder(Actor actor, long folderId) {
        Permission permission = access.require(actor, folderId, Permission.VIEW);
        Folder folder = load(folderId);
        Long parent = folder.getParentId() != null && access.permissionOn(actor, folder.getParentId()).isPresent()
                ? folder.getParentId() : null;
        return new FolderView(folder.getId(), parent, folder.getName(), folder.isInheritAcl(), permission, folder.getVersion());
    }

    /**
     * Creates a folder. Root folders: tenant ADMIN only. Subfolders: MANAGE on the parent. A new
     * folder inherits its parent's access list and has no entries of its own.
     */
    @Transactional
    public FolderView create(Actor actor, FolderDtos.CreateFolder request) {
        String name = request.name().strip();
        if (request.parentId() == null) {
            if (!actor.has(Role.ADMIN)) {
                throw new Errors.ForbiddenException("missing_role", "Only a tenant administrator can create root folders.");
            }
        } else {
            access.require(actor, request.parentId(), Permission.MANAGE);
        }
        requireUniqueName(actor, request.parentId(), name, null);

        Folder folder = folders.saveAndFlush(Folder.create(request.parentId(), name, actor, clock.instant()));
        audit.record(actor, "FOLDER_CREATED", AuditEntity.FOLDER, folder.getId(), null,
                details("name", name, "parentId", request.parentId()));
        Permission permission = access.permissionOn(actor, folder.getId()).orElse(Permission.VIEW);
        return new FolderView(folder.getId(), request.parentId(), name, folder.isInheritAcl(), permission, folder.getVersion());
    }

    @Transactional
    public FolderView rename(Actor actor, long folderId, FolderDtos.RenameFolder request) {
        Permission permission = access.require(actor, folderId, Permission.MANAGE);
        Folder folder = load(folderId);
        if (folder.getVersion() != request.version()) {
            throw Errors.staleVersion("folder");
        }
        String name = request.name().strip();
        String before = folder.getName();
        if (!before.equals(name)) {
            requireUniqueName(actor, folder.getParentId(), name, folderId);
            folder.rename(name, actor, clock.instant());
            folders.flush(); // the optimistic-lock check happens here, inside this method
            audit.record(actor, "FOLDER_RENAMED", AuditEntity.FOLDER, folderId, null, details("from", before, "to", name));
        }
        return new FolderView(folder.getId(), folder.getParentId(), folder.getName(), folder.isInheritAcl(), permission,
                folder.getVersion());
    }

    /** The folder's own access list, plus what it inherits. MANAGE only: the list itself is sensitive. */
    public AclView acl(Actor actor, long folderId) {
        access.require(actor, folderId, Permission.MANAGE);
        return aclView(actor, load(folderId));
    }

    /**
     * Replaces the folder's access list (and its inheritance switch) as a whole.
     *
     * <ul>
     *   <li>{@code version} must be the folder version the editor loaded: two people editing the same
     *       list can't silently overwrite each other (409 {@code stale_version}).</li>
     *   <li>A non-admin can't remove their own MANAGE permission (422 {@code would_lock_you_out}):
     *       the change is applied, the caller's permission re-computed, and the transaction rolled
     *       back if they'd lose it.</li>
     *   <li>The audit event records the list before and after.</li>
     * </ul>
     */
    @Transactional
    public AclView replaceAcl(Actor actor, long folderId, AclUpdate update) {
        access.require(actor, folderId, Permission.MANAGE);
        Folder folder = load(folderId);
        if (folder.getVersion() != update.version()) {
            throw Errors.staleVersion("folder");
        }
        List<AclEntry> entries = normalised(update.entries());
        AclView before = aclView(actor, folder);
        Instant now = clock.instant();

        folder.accessListChanged(update.inheritAcl(), actor, now);
        folders.flush(); // bumps the version, or fails if someone else changed the folder meanwhile
        jdbc.sql("DELETE FROM folder_acl WHERE tenant_id = :tenant AND folder_id = :folder")
                .param("tenant", actor.tenantId()).param("folder", folderId).update();
        for (AclEntry entry : entries) {
            jdbc.sql("""
                    INSERT INTO folder_acl (tenant_id, folder_id, principal_type, principal, permission, granted_by, granted_at)
                    VALUES (:tenant, :folder, :type, :principal, :permission, :by, :at)
                    """)
                    .param("tenant", actor.tenantId())
                    .param("folder", folderId)
                    .param("type", entry.principalType().name())
                    .param("principal", entry.principal())
                    .param("permission", entry.permission().name())
                    .param("by", actor.username())
                    .param("at", OffsetDateTime.ofInstant(now, ZoneOffset.UTC))
                    .update();
        }

        if (!actor.has(Role.ADMIN) && !access.permissionOn(actor, folderId).map(p -> p.includes(Permission.MANAGE)).orElse(false)) {
            throw new Errors.BusinessRuleException("would_lock_you_out",
                    "After this change you would no longer have MANAGE permission on this folder. Keep an entry that "
                            + "gives you MANAGE, or ask an administrator.");
        }
        AclView after = aclView(actor, folder);
        audit.record(actor, "ACL_CHANGED", AuditEntity.FOLDER, folderId, null, details(
                "before", Map.of("inheritAcl", before.inheritAcl(), "entries", before.entries()),
                "after", Map.of("inheritAcl", after.inheritAcl(), "entries", after.entries())));
        return after;
    }

    private Folder load(long folderId) {
        return folders.findById(folderId).orElseThrow(() -> new Errors.NotFoundException("Folder", folderId));
    }

    private AclView aclView(Actor actor, Folder folder) {
        List<AclEntry> own = jdbc.sql("""
                SELECT principal_type, principal, permission FROM folder_acl
                WHERE tenant_id = :tenant AND folder_id = :folder
                ORDER BY principal_type, principal
                """)
                .param("tenant", actor.tenantId())
                .param("folder", folder.getId())
                .query((rs, row) -> new AclEntry(PrincipalType.valueOf(rs.getString("principal_type")),
                        rs.getString("principal"), Permission.valueOf(rs.getString("permission"))))
                .list();
        // Ancestors' entries that reach this folder: climb while each folder on the way inherits.
        List<InheritedEntry> inherited = jdbc.sql("""
                WITH RECURSIVE chain AS (
                    SELECT f.id, f.parent_id, f.inherit_acl, 0 AS depth
                    FROM folders f WHERE f.tenant_id = :tenant AND f.id = :folder
                  UNION ALL
                    SELECT p.id, p.parent_id, p.inherit_acl, c.depth + 1
                    FROM chain c JOIN folders p ON p.tenant_id = :tenant AND p.id = c.parent_id
                    WHERE c.inherit_acl
                )
                SELECT c.id, f.name, a.principal_type, a.principal, a.permission
                FROM chain c
                JOIN folders f ON f.tenant_id = :tenant AND f.id = c.id
                JOIN folder_acl a ON a.tenant_id = :tenant AND a.folder_id = c.id
                WHERE c.depth > 0
                ORDER BY c.depth, a.principal_type, a.principal
                """)
                .param("tenant", actor.tenantId())
                .param("folder", folder.getId())
                .query((rs, row) -> new InheritedEntry(rs.getLong("id"), rs.getString("name"),
                        PrincipalType.valueOf(rs.getString("principal_type")), rs.getString("principal"),
                        Permission.valueOf(rs.getString("permission"))))
                .list();
        return new AclView(folder.getId(), folder.getName(), folder.isInheritAcl(), folder.getVersion(), own, inherited);
    }

    /** Trims principals and refuses duplicates (same type and principal twice). */
    private static List<AclEntry> normalised(List<AclEntry> entries) {
        Set<String> seen = new HashSet<>();
        return entries.stream().map(entry -> {
            String principal = entry.principal().strip();
            if (!seen.add(entry.principalType() + ":" + principal)) {
                throw Errors.BusinessRuleException.forField("duplicate_principal", "entries",
                        entry.principalType() + " " + principal + " appears more than once.");
            }
            return new AclEntry(entry.principalType(), principal, entry.permission());
        }).toList();
    }

    private void requireUniqueName(Actor actor, Long parentId, String name, Long exceptFolderId) {
        boolean taken = jdbc.sql("""
                SELECT EXISTS (
                    SELECT 1 FROM folders
                    WHERE tenant_id = :tenant
                      AND COALESCE(parent_id, 0) = COALESCE(CAST(:parent AS BIGINT), 0)
                      AND lower(name) = lower(:name)
                      AND id <> COALESCE(CAST(:except AS BIGINT), 0))
                """)
                .param("tenant", actor.tenantId())
                .param("parent", parentId)
                .param("name", name)
                .param("except", exceptFolderId)
                .query(Boolean.class).single();
        if (taken) {
            throw new Errors.ConflictException("duplicate_name", "A folder named \"" + name + "\" already exists here.");
        }
    }

    /** A details map for the audit trail that, unlike Map.of, allows null values (a root folder's parent). */
    private static Map<String, Object> details(Object... keysAndValues) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < keysAndValues.length; i += 2) {
            map.put((String) keysAndValues[i], keysAndValues[i + 1]);
        }
        return map;
    }
}
