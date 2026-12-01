package com.docflow.folders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.docflow.IntegrationTest;
import com.docflow.TestUsers;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * Who may see and do what in a folder: access-list entries for users, groups and roles,
 * inheritance down the tree, walls where inheritance is off, and "invisible means 404".
 */
class FolderAccessTests extends IntegrationTest {

    @Test
    void onlyATenantAdminCreatesRootFolders() throws Exception {
        perform("/api/folders", TestUsers.FRED, Map.of("name", unique("Mine-")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("missing_role"));
        long root = rootFolder(TestUsers.ALICE, unique("Root-"));
        assertThat(get("/api/folders/" + root, TestUsers.ALICE).get("permission").asString()).isEqualTo("MANAGE");
    }

    @Test
    void withoutAnEntryAFolderDoesNotExistForYou() throws Exception {
        long root = rootFolder(TestUsers.ALICE, unique("Hidden-"));

        performGet("/api/folders/" + root, TestUsers.NORA).andExpect(status().isNotFound());
        performGet("/api/folders/" + root + "/documents", TestUsers.NORA).andExpect(status().isNotFound());
        assertThat(visibleIds(TestUsers.NORA)).doesNotContain(root);
    }

    @Test
    void entriesApplyToSubfoldersThroughInheritance() throws Exception {
        long root = rootFolder(TestUsers.ALICE, unique("Legal-"));
        long contracts = subfolder(TestUsers.ALICE, root, "Contracts");
        long signed = subfolder(TestUsers.ALICE, contracts, "Signed");
        setAcl(TestUsers.ALICE, root, true, List.of(entry("GROUP", "legal", "VIEW")));

        assertThat(permission(TestUsers.LIAM, signed)).contains("VIEW");
        assertThat(permission(TestUsers.LENA, contracts)).contains("VIEW");
        assertThat(permission(TestUsers.FRED, signed)).isEmpty();
    }

    @Test
    void aFolderWithInheritanceOffIsAWall() throws Exception {
        long root = rootFolder(TestUsers.ALICE, unique("Board-"));
        long minutes = subfolder(TestUsers.ALICE, root, "Minutes");
        long hr = subfolder(TestUsers.ALICE, minutes, "HR cases");
        setAcl(TestUsers.ALICE, root, true, List.of(entry("GROUP", "legal", "VIEW")));
        setAcl(TestUsers.ALICE, minutes, false, List.of(entry("ROLE", "DIRECTOR", "EDIT")));

        assertThat(permission(TestUsers.LIAM, root)).contains("VIEW");
        assertThat(permission(TestUsers.LIAM, minutes)).as("legal's entry stops at the wall").isEmpty();
        assertThat(permission(TestUsers.LIAM, hr)).as("...and below it").isEmpty();
        assertThat(permission(TestUsers.DORA, minutes)).contains("EDIT");
        assertThat(permission(TestUsers.DORA, hr)).as("inherits from the wall folder").contains("EDIT");
        assertThat(permission(TestUsers.DORA, root)).isEmpty();
    }

    @Test
    void theHighestMatchingLevelWins() throws Exception {
        long root = rootFolder(TestUsers.ALICE, unique("Mixed-"));
        long sub = subfolder(TestUsers.ALICE, root, "Sub");
        setAcl(TestUsers.ALICE, root, true, List.of(entry("GROUP", "legal", "VIEW"), entry("USER", "liam", "MANAGE")));
        setAcl(TestUsers.ALICE, sub, true, List.of(entry("GROUP", "legal", "EDIT")));

        assertThat(permission(TestUsers.LIAM, sub)).contains("MANAGE"); // inherited MANAGE beats the local EDIT
        assertThat(permission(TestUsers.LENA, sub)).contains("EDIT");
        assertThat(permission(TestUsers.LENA, root)).contains("VIEW");
    }

    @Test
    void manageIsNeededForSubfoldersEditIsNot() throws Exception {
        long root = rootFolder(TestUsers.ALICE, unique("Team-"));
        setAcl(TestUsers.ALICE, root, true, List.of(entry("USER", "fred", "EDIT"), entry("USER", "liam", "MANAGE")));

        perform("/api/folders", TestUsers.FRED, Map.of("parentId", root, "name", "Fred's"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("missing_permission"));
        long sub = subfolder(TestUsers.LIAM, root, "Liam's");
        assertThat(permission(TestUsers.FRED, sub)).as("new folders inherit").contains("EDIT");

        perform("/api/folders", TestUsers.LIAM, Map.of("parentId", root, "name", "liam's"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("duplicate_name"));
        perform("/api/folders", TestUsers.LIAM, Map.of("parentId", root, "name", "a/b"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void aVisibleFolderUnderAnInvisibleParentShowsAtTheTopWithoutRevealingTheParent() throws Exception {
        long root = rootFolder(TestUsers.ALICE, unique("Secret-parent-"));
        long shared = subfolder(TestUsers.ALICE, root, "Shared with Nora");
        setAcl(TestUsers.ALICE, shared, false, List.of(entry("USER", "nora", "VIEW")));

        JsonNode tree = get("/api/folders", TestUsers.NORA);
        JsonNode mine = tree.get("folders").valueStream().filter(f -> f.get("id").asLong() == shared).findFirst().orElseThrow();
        assertThat(mine.get("parentId").isNull()).isTrue();
        assertThat(visibleIds(TestUsers.NORA)).doesNotContain(root);
        assertThat(tree.get("canCreateRootFolders").asBoolean()).isFalse();
    }

    @Test
    void renamingNeedsManageAndTheCurrentVersion() throws Exception {
        long root = rootFolder(TestUsers.ALICE, unique("Old-"));
        setAcl(TestUsers.ALICE, root, true, List.of(entry("USER", "fred", "EDIT")));
        long version = get("/api/folders/" + root, TestUsers.ALICE).get("version").asLong();

        performPut("/api/folders/" + root, TestUsers.FRED, Map.of("name", "New", "version", version)).andExpect(status().isForbidden());
        JsonNode renamed = read(performPut("/api/folders/" + root, TestUsers.ALICE, Map.of("name", unique("New-"), "version", version))
                .andExpect(status().isOk()));
        assertThat(renamed.get("version").asLong()).isGreaterThan(version);
        performPut("/api/folders/" + root, TestUsers.ALICE, Map.of("name", "Again", "version", version))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("stale_version"));
    }

    private Optional<String> permission(TestUsers.User user, long folderId) throws Exception {
        var result = performGet("/api/folders/" + folderId, user).andReturn().getResponse();
        if (result.getStatus() == 404) {
            return Optional.empty();
        }
        assertThat(result.getStatus()).isEqualTo(200);
        return Optional.of(json.readTree(result.getContentAsString()).get("permission").asString());
    }

    private List<Long> visibleIds(TestUsers.User user) throws Exception {
        return get("/api/folders", user).get("folders").valueStream().map(f -> f.get("id").asLong()).toList();
    }
}
