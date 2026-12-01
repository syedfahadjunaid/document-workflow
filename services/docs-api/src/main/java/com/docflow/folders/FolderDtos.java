package com.docflow.folders;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.List;

/** Request and response shapes of the folder API. */
final class FolderDtos {

    private FolderDtos() {}

    /** No slashes, backslashes or control characters; surrounding spaces are trimmed. */
    static final String NAME_PATTERN = "^[^/\\\\\\p{Cntrl}]+$";

    /**
     * One folder the caller can see.
     *
     * @param parentId   the parent, or null for a root folder <em>or</em> when the caller can't see
     *                   the parent (then the folder shows at the top of their tree, and the parent's
     *                   name isn't revealed)
     * @param permission the caller's effective permission
     */
    record FolderView(long id, Long parentId, String name, boolean inheritAcl, Permission permission, long version) {}

    record FolderTree(boolean canCreateRootFolders, List<FolderView> folders) {}

    /** @param parentId null creates a root folder (tenant ADMIN only) */
    record CreateFolder(
            Long parentId,
            @NotBlank @Size(max = 120) @Pattern(regexp = NAME_PATTERN, message = "must not contain / or \\") String name) {}

    record RenameFolder(
            @NotBlank @Size(max = 120) @Pattern(regexp = NAME_PATTERN, message = "must not contain / or \\") String name,
            @NotNull Long version) {}

    record AclEntry(
            @NotNull PrincipalType principalType,
            @NotBlank @Size(max = 100) String principal,
            @NotNull Permission permission) {}

    /** An entry granted on an ancestor that applies here through inheritance (read-only on this folder). */
    record InheritedEntry(long folderId, String folderName, PrincipalType principalType, String principal, Permission permission) {}

    /**
     * @param entries   this folder's own entries
     * @param inherited entries from ancestors that apply here (empty when inheritance is off)
     */
    record AclView(long folderId, String folderName, boolean inheritAcl, long version, List<AclEntry> entries,
            List<InheritedEntry> inherited) {}

    /** Replaces the folder's access list as a whole; {@code version} is the folder version the editor saw. */
    record AclUpdate(
            @NotNull Boolean inheritAcl,
            @NotNull Long version,
            @NotNull @Size(max = 100) List<@Valid @NotNull AclEntry> entries) {}
}
