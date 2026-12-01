package com.docflow.folders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.docflow.IntegrationTest;
import com.docflow.TestUsers;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** Editing a folder's access list: whole-list replace, optimistic locking, lockout protection, audit. */
class AccessListTests extends IntegrationTest {

    @Test
    void theListShowsOwnAndInheritedEntries() throws Exception {
        long root = rootFolder(TestUsers.ALICE, unique("Acl-"));
        long sub = subfolder(TestUsers.ALICE, root, "Sub");
        setAcl(TestUsers.ALICE, root, true, List.of(entry("GROUP", "legal", "VIEW")));
        setAcl(TestUsers.ALICE, sub, true, List.of(entry("USER", "fred", "EDIT")));

        JsonNode acl = get("/api/folders/" + sub + "/acl", TestUsers.ALICE);
        assertThat(acl.get("inheritAcl").asBoolean()).isTrue();
        assertThat(acl.get("entries")).hasSize(1);
        assertThat(acl.get("entries").get(0).get("principal").asString()).isEqualTo("fred");
        assertThat(acl.get("inherited")).hasSize(1);
        assertThat(acl.get("inherited").get(0).get("folderId").asLong()).isEqualTo(root);
        assertThat(acl.get("inherited").get(0).get("principal").asString()).isEqualTo("legal");

        setAcl(TestUsers.ALICE, sub, false, List.of(entry("USER", "fred", "EDIT")));
        assertThat(get("/api/folders/" + sub + "/acl", TestUsers.ALICE).get("inherited")).isEmpty();
    }

    @Test
    void readingOrChangingTheListNeedsManage() throws Exception {
        long root = rootFolder(TestUsers.ALICE, unique("Acl-"));
        setAcl(TestUsers.ALICE, root, true, List.of(entry("USER", "fred", "EDIT")));

        performGet("/api/folders/" + root + "/acl", TestUsers.FRED).andExpect(status().isForbidden());
        performGet("/api/folders/" + root + "/acl", TestUsers.NORA).andExpect(status().isNotFound());
    }

    @Test
    void twoEditorsCantOverwriteEachOther() throws Exception {
        long root = rootFolder(TestUsers.ALICE, unique("Acl-"));
        long version = get("/api/folders/" + root + "/acl", TestUsers.ALICE).get("version").asLong();

        performPut("/api/folders/" + root + "/acl", TestUsers.ALICE,
                Map.of("inheritAcl", true, "version", version, "entries", List.of(entry("GROUP", "legal", "VIEW"))))
                .andExpect(status().isOk());
        performPut("/api/folders/" + root + "/acl", TestUsers.ALICE,
                Map.of("inheritAcl", true, "version", version, "entries", List.of(entry("GROUP", "finance", "VIEW"))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("stale_version"));
    }

    @Test
    void aManagerCantRemoveTheirOwnManagePermission() throws Exception {
        long root = rootFolder(TestUsers.ALICE, unique("Acl-"));
        setAcl(TestUsers.ALICE, root, true, List.of(entry("USER", "liam", "MANAGE")));
        long version = get("/api/folders/" + root + "/acl", TestUsers.LIAM).get("version").asLong();

        performPut("/api/folders/" + root + "/acl", TestUsers.LIAM,
                Map.of("inheritAcl", true, "version", version, "entries", List.of(entry("USER", "liam", "EDIT"))))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("would_lock_you_out"));
        // Rolled back: Liam still manages it.
        assertThat(get("/api/folders/" + root, TestUsers.LIAM).get("permission").asString()).isEqualTo("MANAGE");
        // Through a group he keeps MANAGE, so this one is fine.
        setAcl(TestUsers.LIAM, root, true, List.of(entry("GROUP", "legal", "MANAGE")));
    }

    @Test
    void duplicateAndMalformedEntriesAreRefused() throws Exception {
        long root = rootFolder(TestUsers.ALICE, unique("Acl-"));
        long version = get("/api/folders/" + root + "/acl", TestUsers.ALICE).get("version").asLong();

        performPut("/api/folders/" + root + "/acl", TestUsers.ALICE, Map.of("inheritAcl", true, "version", version,
                "entries", List.of(entry("USER", "fred", "VIEW"), entry("USER", " fred ", "EDIT"))))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("duplicate_principal"));
        performPut("/api/folders/" + root + "/acl", TestUsers.ALICE, Map.of("inheritAcl", true, "version", version,
                "entries", List.of(entry("TEAM", "fred", "VIEW"))))
                .andExpect(status().isBadRequest());
    }

    @Test
    void everyChangeIsAuditedWithTheListBeforeAndAfter() throws Exception {
        long root = rootFolder(TestUsers.ALICE, unique("Acl-"));
        setAcl(TestUsers.ALICE, root, true, List.of(entry("GROUP", "legal", "VIEW")));
        setAcl(TestUsers.ALICE, root, false, List.of(entry("GROUP", "legal", "EDIT")));

        JsonNode event = get("/api/audit?limit=200", TestUsers.AUDREY).valueStream()
                .filter(e -> e.get("action").asString().equals("ACL_CHANGED") && e.get("entityId").asString().equals(String.valueOf(root)))
                .findFirst().orElseThrow(); // newest first
        assertThat(event.get("actor").asString()).isEqualTo("alice");
        assertThat(event.get("details").get("before").get("inheritAcl").asBoolean()).isTrue();
        assertThat(event.get("details").get("before").get("entries").get(0).get("permission").asString()).isEqualTo("VIEW");
        assertThat(event.get("details").get("after").get("inheritAcl").asBoolean()).isFalse();
        assertThat(event.get("details").get("after").get("entries").get(0).get("permission").asString()).isEqualTo("EDIT");
    }
}
