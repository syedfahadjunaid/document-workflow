package com.docflow.folders;

import com.docflow.shared.Actor;
import com.docflow.shared.Errors;
import com.docflow.shared.Role;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Answers "what may this person do in this folder?" for every module. The one place permissions
 * are computed, so the folder tree, document pages, uploads, downloads (and later search) can't
 * disagree.
 *
 * <p>How the effective permission is found, for a user with their groups and roles:
 * <ol>
 *   <li>Start at the folder. Collect its access-list entries that match the user (USER = their
 *       username, GROUP = one of their groups, ROLE = one of their roles).</li>
 *   <li>If the folder inherits ({@code inherit_acl}), move to its parent and collect there too;
 *       keep climbing while each folder inherits. A folder with inheritance off is a wall: nothing
 *       granted above it applies below it.</li>
 *   <li>The effective permission is the highest level collected. Nothing collected = no access,
 *       and the folder (with everything in it) answers 404, as if it didn't exist.</li>
 * </ol>
 * A tenant ADMIN has MANAGE everywhere in their tenant, regardless of access lists.
 *
 * <p>It's one recursive SQL query ({@code WITH RECURSIVE}) climbing the tree, run inside the
 * caller's transaction (so row-level security limits it to the caller's tenant).
 */
@Service
@Transactional(readOnly = true)
public class FolderAccess {

    /**
     * The folders to evaluate are chosen by the {@code %s} filter (a constant from this class, never
     * user input); each starts a chain that climbs to its ancestors while they inherit.
     */
    private static final String EFFECTIVE_PERMISSIONS = """
            WITH RECURSIVE chain AS (
                SELECT f.id AS folder_id, f.id AS source_id, f.parent_id, f.inherit_acl
                FROM folders f
                WHERE f.tenant_id = :tenant %s
              UNION ALL
                SELECT c.folder_id, p.id, p.parent_id, p.inherit_acl
                FROM chain c
                JOIN folders p ON p.tenant_id = :tenant AND p.id = c.parent_id
                WHERE c.inherit_acl            -- climb only out of a folder that inherits
            )
            SELECT c.folder_id,
                   MAX(CASE a.permission WHEN 'VIEW' THEN 1 WHEN 'EDIT' THEN 2 WHEN 'MANAGE' THEN 3 END) AS level
            FROM chain c
            JOIN folder_acl a ON a.tenant_id = :tenant AND a.folder_id = c.source_id
            WHERE (a.principal_type = 'USER' AND a.principal = :username)
               OR (a.principal_type = 'GROUP' AND a.principal IN (:groups))
               OR (a.principal_type = 'ROLE' AND a.principal IN (:roles))
            GROUP BY c.folder_id
            """;

    private final JdbcClient jdbc;

    FolderAccess(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Every folder the actor may at least VIEW, with their effective permission on it. */
    public Map<Long, Permission> visibleFolders(Actor actor) {
        Map<Long, Permission> result = new HashMap<>();
        if (actor.has(Role.ADMIN)) {
            jdbc.sql("SELECT id FROM folders WHERE tenant_id = :tenant")
                    .param("tenant", actor.tenantId())
                    .query((RowCallbackHandler) rs -> result.put(rs.getLong("id"), Permission.MANAGE));
            return result;
        }
        principals(jdbc.sql(EFFECTIVE_PERMISSIONS.formatted("")), actor)
                .query((RowCallbackHandler) rs -> result.put(rs.getLong("folder_id"), Permission.ofLevel(rs.getInt("level"))));
        return result;
    }

    /** The actor's effective permission on one folder; empty if they may not see it (or it doesn't exist). */
    public Optional<Permission> permissionOn(Actor actor, long folderId) {
        if (actor.has(Role.ADMIN)) {
            boolean exists = jdbc.sql("SELECT EXISTS (SELECT 1 FROM folders WHERE tenant_id = :tenant AND id = :id)")
                    .param("tenant", actor.tenantId())
                    .param("id", folderId)
                    .query(Boolean.class).single();
            return exists ? Optional.of(Permission.MANAGE) : Optional.empty();
        }
        return principals(jdbc.sql(EFFECTIVE_PERMISSIONS.formatted("AND f.id = :folderId")), actor)
                .param("folderId", folderId)
                .query((rs, row) -> Permission.ofLevel(rs.getInt("level")))
                .optional();
    }

    /**
     * Checks the actor has at least {@code needed} on the folder.
     *
     * @return the actor's effective permission
     * @throws Errors.NotFoundException  if they can't see the folder at all (or it doesn't exist)
     * @throws Errors.ForbiddenException if they can see it but need more
     */
    public Permission require(Actor actor, long folderId, Permission needed) {
        Permission permission = permissionOn(actor, folderId).orElseThrow(() -> new Errors.NotFoundException("Folder", folderId));
        if (!permission.includes(needed)) {
            throw new Errors.ForbiddenException("missing_permission",
                    "You need " + needed + " permission on this folder (you have " + permission + ").");
        }
        return permission;
    }

    private static JdbcClient.StatementSpec principals(JdbcClient.StatementSpec statement, Actor actor) {
        return statement
                .param("tenant", actor.tenantId())
                .param("username", actor.username())
                // "" never matches (principals are non-empty), and keeps "IN (...)" valid when a list is empty.
                .param("groups", withSentinel(actor.groups()))
                .param("roles", withSentinel(actor.roleNames()));
    }

    private static List<String> withSentinel(Collection<String> values) {
        List<String> list = new ArrayList<>(values);
        list.add("");
        return list;
    }
}
