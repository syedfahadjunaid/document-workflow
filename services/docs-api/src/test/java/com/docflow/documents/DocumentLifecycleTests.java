package com.docflow.documents;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.docflow.IntegrationTest;
import com.docflow.TestUsers;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** Renaming, archiving and restoring, with the state machine and optimistic locking in play. */
class DocumentLifecycleTests extends IntegrationTest {

    @Test
    void theServerSaysWhatEachReaderMayDo() throws Exception {
        long folder = folderFor(TestUsers.ALICE, TestUsers.FRED);
        setAcl(TestUsers.ALICE, folder, true, List.of(entry("USER", "fred", "EDIT"), entry("GROUP", "legal", "VIEW")));
        long id = createDocument(TestUsers.FRED, folder, "Rules", randomContent()).get("id").asLong();

        JsonNode asEditor = get("/api/documents/" + id, TestUsers.FRED);
        assertThat(asEditor.get("permission").asString()).isEqualTo("EDIT");
        assertThat(asEditor.get("allowedActions").valueStream().map(JsonNode::asString).toList())
                .containsExactly("rename", "archive");
        assertThat(asEditor.get("canUploadVersion").asBoolean()).isTrue();

        JsonNode asViewer = get("/api/documents/" + id, TestUsers.LIAM);
        assertThat(asViewer.get("permission").asString()).isEqualTo("VIEW");
        assertThat(asViewer.get("allowedActions")).isEmpty();
        assertThat(asViewer.get("canUploadVersion").asBoolean()).isFalse();
        performPut("/api/documents/" + id, TestUsers.LIAM, Map.of("title", "Mine now", "version", asViewer.get("version").asLong()))
                .andExpect(status().isForbidden());
    }

    @Test
    void renamingUsesTheVersionTheEditorSaw() throws Exception {
        long folder = folderFor(TestUsers.ALICE, TestUsers.FRED);
        JsonNode created = createDocument(TestUsers.FRED, folder, "Draft name", randomContent());
        long id = created.get("id").asLong();
        long version = created.get("version").asLong();

        JsonNode renamed = read(performPut("/api/documents/" + id, TestUsers.FRED, Map.of("title", "  Final name ", "version", version))
                .andExpect(status().isOk()));
        assertThat(renamed.get("title").asString()).isEqualTo("Final name");

        // A second editor who loaded the old version is told to reload, not silently overwritten.
        performPut("/api/documents/" + id, TestUsers.FRED, Map.of("title", "Other name", "version", version))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("stale_version"));
    }

    @Test
    void anArchivedDocumentIsHiddenFrozenAndCanBeRestored() throws Exception {
        long folder = folderFor(TestUsers.ALICE, TestUsers.FRED);
        JsonNode document = createDocument(TestUsers.FRED, folder, "Old policy", randomContent());
        long id = document.get("id").asLong();

        JsonNode archived = post("/api/documents/" + id + "/actions/archive", TestUsers.FRED,
                Map.of("version", document.get("version").asLong()));
        assertThat(archived.get("status").asString()).isEqualTo("ARCHIVED");
        assertThat(archived.get("allowedActions").valueStream().map(JsonNode::asString).toList()).containsExactly("restore");

        assertThat(get("/api/folders/" + folder + "/documents", TestUsers.FRED)).isEmpty();
        assertThat(get("/api/folders/" + folder + "/documents?includeArchived=true", TestUsers.FRED)).hasSize(1);
        // Frozen: no new versions, no second archive.
        perform("/api/uploads", TestUsers.FRED, newVersion(id, 1, randomContent()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("invalid_transition"));
        perform("/api/documents/" + id + "/actions/archive", TestUsers.FRED, Map.of("version", archived.get("version").asLong()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("invalid_transition"));

        JsonNode restored = post("/api/documents/" + id + "/actions/restore", TestUsers.FRED,
                Map.of("version", archived.get("version").asLong()));
        assertThat(restored.get("status").asString()).isEqualTo("DRAFT");
        assertThat(get("/api/documents/" + id + "/history", TestUsers.FRED).valueStream()
                .map(event -> event.get("action").asString()).toList())
                .containsExactly("DOCUMENT_RESTORED", "DOCUMENT_ARCHIVED", "VERSION_ADDED", "DOCUMENT_CREATED");
    }

    @Test
    void unknownActionsAreNotFound() throws Exception {
        long folder = folderFor(TestUsers.ALICE, TestUsers.FRED);
        JsonNode document = createDocument(TestUsers.FRED, folder, "Doc", randomContent());
        perform("/api/documents/" + document.get("id").asLong() + "/actions/publish", TestUsers.FRED,
                Map.of("version", document.get("version").asLong()))
                .andExpect(status().isNotFound());
    }
}
