package com.docflow.retention;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.docflow.IntegrationTest;
import com.docflow.TestUsers;
import com.docflow.storage.BlobStorage;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import tools.jackson.databind.JsonNode;

/**
 * Retention deletes the files of replaced versions after the folder's policy period, and nothing
 * else: never the current or published version, never anything under a legal hold, never bytes
 * another version still uses. Records, signatures and audit events stay.
 */
class RetentionTests extends IntegrationTest {

    @Autowired
    private BlobStorage storage;

    @Test
    void replacedVersionsGoAfterThePeriodTheCurrentOneStays() throws Exception {
        long folder = folderWithPolicy(30);
        byte[] first = randomContent();
        long document = createDocument(TestUsers.FRED, folder, "Policy", first).get("id").asLong();
        byte[] second = randomContent();
        upload(TestUsers.FRED, newVersion(document, 1, second), second);
        byte[] third = randomContent();
        upload(TestUsers.FRED, newVersion(document, 2, third), third);

        clock.advance(Duration.ofDays(29));
        runNow();
        assertThat(deleted(document)).as("not yet").isEmpty();

        clock.advance(Duration.ofDays(2));
        JsonNode run = runNow();
        assertThat(run.get("versionsDeleted").asInt()).isGreaterThanOrEqualTo(2);
        assertThat(run.get("filesRemoved").asInt()).isGreaterThanOrEqualTo(2);

        JsonNode versions = get("/api/documents/" + document, TestUsers.FRED).get("versions");
        assertThat(versions.valueStream().map(v -> v.get("number").asInt() + ":" + !v.get("deletedAt").isNull()))
                .containsExactly("3:false", "2:true", "1:true");
        performGet("/api/documents/" + document + "/versions/1/download-url", TestUsers.FRED)
                .andExpect(status().isGone()).andExpect(jsonPath("$.code").value("version_deleted"));
        get("/api/documents/" + document + "/versions/3/download-url", TestUsers.FRED);
        assertThat(storage.exists(BlobStorage.blobKey("acme", sha256(first)))).as("the bytes are gone").isFalse();

        JsonNode history = get("/api/documents/" + document + "/history", TestUsers.FRED);
        assertThat(history.valueStream().filter(e -> e.get("action").asString().equals("VERSION_FILE_DELETED"))
                .map(e -> e.get("actor").asString())).containsExactly("system", "system");
        String textStatus = superuser().sql("SELECT status FROM blob_texts WHERE tenant_id = 'acme' AND sha256 = :sha")
                .param("sha", sha256(first)).query(String.class).single();
        assertThat(textStatus).as("the extracted text goes with the file").isEqualTo("PURGED");
        assertThat(runNow().get("versionsDeleted").asInt()).as("nothing left to do").isZero();
    }

    @Test
    void thePublishedVersionStaysEvenWhenReplaced() throws Exception {
        long folder = folderWithPolicy(1);
        long document = createDocument(TestUsers.FRED, folder, "Published", randomContent()).get("id").asLong();
        submitReview(TestUsers.FRED, document, "policy-review").andExpect(status().isCreated());
        decide(TestUsers.LIAM, taskOn(TestUsers.LIAM, document), "approve", null).andExpect(status().isOk());
        decide(TestUsers.DORA, taskOn(TestUsers.DORA, document), "approve", null).andExpect(status().isOk());
        decide(TestUsers.VICTOR, taskOn(TestUsers.VICTOR, document), "approve", null).andExpect(status().isOk());
        byte[] draft = randomContent();
        upload(TestUsers.FRED, newVersion(document, 1, draft), draft); // a new draft; v1 stays the published one

        clock.advance(Duration.ofDays(5));
        runNow();
        JsonNode detail = get("/api/documents/" + document, TestUsers.FRED);
        assertThat(detail.get("publishedVersionNumber").asInt()).isEqualTo(1);
        assertThat(detail.get("versions").valueStream().allMatch(v -> v.get("deletedAt").isNull())).isTrue();
    }

    @Test
    void theNearestPolicyWins() throws Exception {
        long parent = folderWithPolicy(10);
        long child = subfolder(TestUsers.ALICE, parent, unique("Archive-"));
        put("/api/folders/" + child + "/retention", Map.of("keepReplacedDays", 365));
        long inParent = documentWithTwoVersions(parent);
        long inChild = documentWithTwoVersions(child);

        JsonNode retention = get("/api/folders/" + child + "/retention", TestUsers.FRED);
        assertThat(retention.get("effective").get("keepReplacedDays").asInt()).isEqualTo(365);
        clock.advance(Duration.ofDays(11));
        runNow();
        assertThat(deleted(inParent)).containsExactly(1);
        assertThat(deleted(inChild)).isEmpty();
    }

    @Test
    void aLegalHoldOnTheDocumentOrAnyFolderAboveStopsDeletionUntilReleased() throws Exception {
        long parent = folderWithPolicy(1);
        long child = subfolder(TestUsers.ALICE, parent, unique("Matter-"));
        long heldDocument = documentWithTwoVersions(parent);
        long inHeldFolder = documentWithTwoVersions(child);
        long documentHold = post("/api/legal-holds", TestUsers.ALICE, Map.of("documentId", heldDocument, "reason", "Case 2026-17"))
                .get("id").asLong();
        long folderHold = post("/api/legal-holds", TestUsers.ALICE, Map.of("folderId", parent, "reason", "Audit 2026"))
                .get("id").asLong();

        clock.advance(Duration.ofDays(2));
        runNow();
        assertThat(deleted(heldDocument)).isEmpty();
        assertThat(deleted(inHeldFolder)).as("held through the folder above").isEmpty();
        JsonNode retention = get("/api/documents/" + inHeldFolder + "/retention", TestUsers.FRED);
        assertThat(retention.get("holds").valueStream().map(h -> h.get("reason").asString())).containsExactly("Audit 2026");

        post("/api/legal-holds/" + folderHold + "/release", TestUsers.ALICE, Map.of("reason", "Audit closed"));
        runNow();
        assertThat(deleted(inHeldFolder)).containsExactly(1);
        assertThat(deleted(heldDocument)).as("its own hold still holds").isEmpty();

        post("/api/legal-holds/" + documentHold + "/release", TestUsers.ALICE, Map.of("reason", "Case settled"));
        runNow();
        assertThat(deleted(heldDocument)).containsExactly(1);
        perform("/api/legal-holds/" + documentHold + "/release", TestUsers.ALICE, Map.of("reason", "Again"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("hold_released"));
        JsonNode all = get("/api/legal-holds?includeReleased=true", TestUsers.AUDREY);
        assertThat(all.valueStream().filter(h -> h.get("id").asLong() == documentHold).findFirst().orElseThrow()
                .get("releaseReason").asString()).isEqualTo("Case settled");
    }

    @Test
    void bytesAnotherVersionStillUsesAreKept() throws Exception {
        long folder = folderWithPolicy(1);
        byte[] shared = randomContent();
        long document = createDocument(TestUsers.FRED, folder, "Original", shared).get("id").asLong();
        long copy = createDocument(TestUsers.FRED, folderFor(TestUsers.ALICE, TestUsers.FRED), "Copy", shared).get("id").asLong();
        byte[] second = randomContent();
        upload(TestUsers.FRED, newVersion(document, 1, second), second);

        clock.advance(Duration.ofDays(2));
        runNow();
        assertThat(deleted(document)).containsExactly(1);
        assertThat(storage.exists(BlobStorage.blobKey("acme", sha256(shared)))).as("the copy still uses the bytes").isTrue();
        get("/api/documents/" + copy + "/versions/1/download-url", TestUsers.FRED);
    }

    @Test
    void contentWhoseBytesWereDeletedIsStoredAgainWhenUploadedAgain() throws Exception {
        long folder = folderWithPolicy(1);
        byte[] content = randomContent();
        long document = createDocument(TestUsers.FRED, folder, "Gone", content).get("id").asLong();
        byte[] next = randomContent();
        upload(TestUsers.FRED, newVersion(document, 1, next), next);
        clock.advance(Duration.ofDays(2));
        runNow();
        assertThat(storage.exists(BlobStorage.blobKey("acme", sha256(content)))).isFalse();

        JsonNode started = startUpload(TestUsers.FRED, newDocument(folderFor(TestUsers.ALICE, TestUsers.FRED), "Back again", content));
        assertThat(started.get("alreadyStored").asBoolean()).as("deleted bytes don't count as stored").isFalse();
        assertThat(putFile(started, content)).isEqualTo(200);
        JsonNode back = read(complete(TestUsers.FRED, started).andExpect(status().isOk()));
        assertThat(storage.exists(BlobStorage.blobKey("acme", sha256(content)))).isTrue();
        get("/api/documents/" + back.get("id").asLong() + "/versions/1/download-url", TestUsers.FRED);
        long marks = superuser().sql("SELECT count(*) FROM blob_purges WHERE tenant_id = 'acme' AND sha256 = :sha")
                .param("sha", sha256(content)).query(Long.class).single();
        assertThat(marks).as("no longer marked deleted").isZero();
    }

    @Test
    void onlyAdminsChangePoliciesAndHoldsOrRunRetention() throws Exception {
        long folder = folderFor(TestUsers.ALICE, TestUsers.FRED);
        mvc.perform(MockMvcRequestBuilders.put("/api/folders/" + folder + "/retention").with(TestUsers.FRED.bearer())
                .contentType("application/json").content("{\"keepReplacedDays\": 1}")).andExpect(status().isForbidden());
        perform("/api/legal-holds", TestUsers.FRED, Map.of("folderId", folder, "reason", "x")).andExpect(status().isForbidden());
        perform("/api/retention/run", TestUsers.FRED, Map.of()).andExpect(status().isForbidden());
        performGet("/api/legal-holds", TestUsers.FRED).andExpect(status().isForbidden());
        get("/api/folders/" + folder + "/retention", TestUsers.FRED); // reading is for whoever sees the folder
        performGet("/api/folders/" + folder + "/retention", TestUsers.LIAM).andExpect(status().isNotFound());
        perform("/api/legal-holds", TestUsers.ALICE, Map.of("folderId", folder, "documentId", 1, "reason", "both"))
                .andExpect(status().isUnprocessableContent()).andExpect(jsonPath("$.code").value("invalid_target"));
    }

    @Test
    void policiesAreAuditedAndTheRecordsOfDeletionAreAppendOnly() throws Exception {
        long folder = folderWithPolicy(7);
        put("/api/folders/" + folder + "/retention", Map.of("keepReplacedDays", 14));
        mvc.perform(MockMvcRequestBuilders.delete("/api/folders/" + folder + "/retention").with(TestUsers.ALICE.bearer()))
                .andExpect(status().isNoContent());
        List<String> actions = superuser().sql("""
                SELECT action FROM audit_events WHERE tenant_id = 'acme' AND entity_type = 'FOLDER' AND entity_id = :folder
                  AND action LIKE 'RETENTION%' ORDER BY id
                """).param("folder", String.valueOf(folder)).query(String.class).list();
        assertThat(actions).containsExactly("RETENTION_POLICY_SET", "RETENTION_POLICY_SET", "RETENTION_POLICY_REMOVED");

        long purged = documentWithTwoVersions(folderWithPolicy(1));
        long hold = post("/api/legal-holds", TestUsers.ALICE, Map.of("documentId", purged, "reason", "Keep")).get("id").asLong();
        post("/api/legal-holds/" + hold + "/release", TestUsers.ALICE, Map.of("reason", "Done"));
        clock.advance(Duration.ofDays(2));
        runNow();
        assertThat(deleted(purged)).containsExactly(1);
        assertThatThrownBy(() -> superuser().sql("DELETE FROM version_purges WHERE tenant_id = 'acme' AND document_id = :id")
                .param("id", purged).update()).hasMessageContaining("append-only");
        assertThatThrownBy(() -> superuser().sql("UPDATE legal_holds SET reason = 'Changed' WHERE id = :id")
                .param("id", hold).update()).hasMessageContaining("released already");
        assertThatThrownBy(() -> superuser().sql("DELETE FROM legal_holds WHERE id = :id")
                .param("id", hold).update()).hasMessageContaining("legal holds are history");
    }

    // ---- helpers -------------------------------------------------------------------------------------

    /** A folder where fred may EDIT, with a retention policy. */
    private long folderWithPolicy(int days) throws Exception {
        long folder = folderFor(TestUsers.ALICE, TestUsers.FRED);
        put("/api/folders/" + folder + "/retention", Map.of("keepReplacedDays", days));
        return folder;
    }

    private long documentWithTwoVersions(long folder) throws Exception {
        long document = createDocument(TestUsers.ALICE, folder, unique("Doc-"), randomContent()).get("id").asLong();
        byte[] second = randomContent();
        upload(TestUsers.ALICE, newVersion(document, 1, second), second);
        return document;
    }

    /** The numbers of the document's versions whose files were deleted. */
    private List<Integer> deleted(long document) throws Exception {
        return get("/api/documents/" + document, TestUsers.ALICE).get("versions").valueStream()
                .filter(v -> !v.get("deletedAt").isNull()).map(v -> v.get("number").asInt()).toList();
    }

    private JsonNode runNow() throws Exception {
        return post("/api/retention/run", TestUsers.ALICE, Map.of());
    }

    private void put(String path, Object body) throws Exception {
        performPut(path, TestUsers.ALICE, body).andExpect(status().isOk());
    }
}
