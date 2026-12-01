package com.docflow.documents;

import static org.assertj.core.api.Assertions.assertThat;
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
import tools.jackson.databind.JsonNode;

/**
 * The upload flow end to end against real Postgres and SeaweedFS: start (presigned URL), PUT the
 * bytes straight to the store, complete (the API re-hashes what arrived and records the version).
 */
class UploadFlowTests extends IntegrationTest {

    @Autowired
    BlobStorage storage;

    @Test
    void aVerifiedUploadBecomesVersionOneOfANewDocument() throws Exception {
        long folder = folderFor(TestUsers.ALICE, TestUsers.FRED);
        byte[] content = randomContent();

        JsonNode started = startUpload(TestUsers.FRED, newDocument(folder, "Travel policy", content));
        assertThat(started.get("alreadyStored").asBoolean()).isFalse();
        assertThat(started.get("uploadUrl").asString()).contains("/docflow-blobs/acme/staging/" + started.get("uploadId").asString());
        // The declared SHA-256 is part of the signature: the client must send it as a header.
        assertThat(started.get("uploadHeaders").has("x-amz-checksum-sha256")).isTrue();

        assertThat(putFile(started, content)).isEqualTo(200);
        JsonNode document = read(complete(TestUsers.FRED, started).andExpect(status().isOk()));

        assertThat(document.get("title").asString()).isEqualTo("Travel policy");
        assertThat(document.get("status").asString()).isEqualTo("DRAFT");
        assertThat(document.get("owner").asString()).isEqualTo("fred");
        assertThat(document.get("currentVersionNumber").asInt()).isEqualTo(1);
        JsonNode version = document.get("versions").get(0);
        assertThat(version.get("number").asInt()).isEqualTo(1);
        assertThat(version.get("sha256").asString()).isEqualTo(sha256(content));
        assertThat(version.get("sizeBytes").asLong()).isEqualTo(content.length);
        assertThat(version.get("fileName").asString()).isEqualTo("Travel policy.pdf");

        // Content-addressed: stored under its own hash; the staged copy is gone.
        assertThat(storage.exists(BlobStorage.blobKey("acme", sha256(content)))).isTrue();
        assertThat(storage.exists("acme/staging/" + started.get("uploadId").asString())).isFalse();

        List<String> actions = actionsInHistory(TestUsers.FRED, document.get("id").asLong());
        assertThat(actions).containsExactly("VERSION_ADDED", "DOCUMENT_CREATED");
    }

    @Test
    void identicalContentIsStoredOnceAndNeedsNoUpload() throws Exception {
        long folder = folderFor(TestUsers.ALICE, TestUsers.FRED);
        byte[] content = randomContent();
        createDocument(TestUsers.FRED, folder, "Original", content);

        JsonNode started = startUpload(TestUsers.FRED, newDocument(folder, "Copy", content));
        assertThat(started.get("alreadyStored").asBoolean()).isTrue();
        assertThat(started.get("uploadUrl").isNull()).isTrue();
        JsonNode copy = read(complete(TestUsers.FRED, started).andExpect(status().isOk()));

        assertThat(copy.get("versions").get(0).get("sha256").asString()).isEqualTo(sha256(content));
        long blobRows = superuser().sql("SELECT count(*) FROM blobs WHERE tenant_id = 'acme' AND sha256 = :sha")
                .param("sha", sha256(content)).query(Long.class).single();
        assertThat(blobRows).isEqualTo(1);
        JsonNode added = get("/api/documents/" + copy.get("id").asLong() + "/history", TestUsers.FRED).get(0);
        assertThat(added.get("action").asString()).isEqualTo("VERSION_ADDED");
        assertThat(added.get("details").get("deduplicated").asBoolean()).isTrue();
    }

    @Test
    void deduplicationIsPerTenantSoItRevealsNothingAboutOtherTenants() throws Exception {
        byte[] content = randomContent();
        createDocument(TestUsers.FRED, folderFor(TestUsers.ALICE, TestUsers.FRED), "Acme's file", content);

        long globexFolder = folderFor(TestUsers.GARY, TestUsers.GWEN);
        JsonNode started = startUpload(TestUsers.GWEN, newDocument(globexFolder, "Same bytes", content));

        assertThat(started.get("alreadyStored").asBoolean()).isFalse();
        assertThat(started.get("uploadUrl").asString()).contains("/globex/staging/");
    }

    @Test
    void theStoreRefusesBytesThatDontMatchTheSignedChecksum() throws Exception {
        long folder = folderFor(TestUsers.ALICE, TestUsers.FRED);
        byte[] declared = randomContent();
        JsonNode started = startUpload(TestUsers.FRED, newDocument(folder, "Tampered", declared));

        byte[] other = randomContent(); // same length, different bytes
        assertThat(other).hasSameSizeAs(declared);
        assertThat(putFile(started, other)).isEqualTo(400);

        // Nothing arrived, so the upload goes back to PENDING and can still be completed properly.
        complete(TestUsers.FRED, started).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("file_not_uploaded"));
        assertThat(putFile(started, declared)).isEqualTo(200);
        complete(TestUsers.FRED, started).andExpect(status().isOk());
    }

    @Test
    void theApiRecomputesTheHashAndRejectsAMismatch() throws Exception {
        // Simulates a store that didn't enforce the checksum: wrong bytes land in the staging key.
        long folder = folderFor(TestUsers.ALICE, TestUsers.FRED);
        byte[] declared = randomContent();
        JsonNode started = startUpload(TestUsers.FRED, newDocument(folder, "Swapped", declared));
        String stagingKey = "acme/staging/" + started.get("uploadId").asString();
        byte[] swapped = randomContent();
        storage.put(stagingKey, swapped);

        complete(TestUsers.FRED, started)
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("checksum_mismatch"));

        assertThat(uploadStatus(started)).isEqualTo("REJECTED");
        assertThat(storage.exists(stagingKey)).as("rejected bytes are deleted").isFalse();
        assertThat(storage.exists(BlobStorage.blobKey("acme", sha256(swapped)))).isFalse();
        JsonNode rejection = superuser().sql("""
                SELECT details::text FROM audit_events WHERE entity_id = :id AND action = 'UPLOAD_REJECTED'
                """).param("id", started.get("uploadId").asString()).query((rs, row) -> json.readTree(rs.getString(1))).single();
        assertThat(rejection.get("code").asString()).isEqualTo("checksum_mismatch");
        assertThat(rejection.get("actualSha256").asString()).isEqualTo(sha256(swapped));
        // A rejected upload stays rejected.
        complete(TestUsers.FRED, started).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("upload_rejected"));
    }

    @Test
    void aSizeMismatchIsRejected() throws Exception {
        long folder = folderFor(TestUsers.ALICE, TestUsers.FRED);
        byte[] declared = randomContent();
        JsonNode started = startUpload(TestUsers.FRED, newDocument(folder, "Short", declared));
        storage.put("acme/staging/" + started.get("uploadId").asString(), "too short".getBytes());

        complete(TestUsers.FRED, started)
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("size_mismatch"));
    }

    @Test
    void completingTwiceAnswersWithTheSameDocument() throws Exception {
        long folder = folderFor(TestUsers.ALICE, TestUsers.FRED);
        byte[] content = randomContent();
        JsonNode started = startUpload(TestUsers.FRED, newDocument(folder, "Retry", content));
        putFile(started, content);

        JsonNode first = read(complete(TestUsers.FRED, started).andExpect(status().isOk()));
        JsonNode second = read(complete(TestUsers.FRED, started).andExpect(status().isOk()));

        assertThat(second.get("id").asLong()).isEqualTo(first.get("id").asLong());
        assertThat(second.get("versions")).hasSize(1);
    }

    @Test
    void onlyTheUploaderCanCompleteAnUpload() throws Exception {
        long folder = folderFor(TestUsers.ALICE, TestUsers.FRED);
        setAcl(TestUsers.ALICE, folder, true, List.of(entry("USER", "fred", "EDIT"), entry("GROUP", "legal", "EDIT")));
        byte[] content = randomContent();
        JsonNode started = startUpload(TestUsers.FRED, newDocument(folder, "Mine", content));
        putFile(started, content);

        complete(TestUsers.LIAM, started).andExpect(status().isNotFound());
        complete(TestUsers.FRED, started).andExpect(status().isOk());
    }

    @Test
    void permissionsDecideWhoMayUpload() throws Exception {
        long folder = folderFor(TestUsers.ALICE, TestUsers.FRED);
        setAcl(TestUsers.ALICE, folder, true, List.of(entry("USER", "fred", "EDIT"), entry("GROUP", "legal", "VIEW")));
        byte[] content = randomContent();

        // VIEW only: may see the folder, may not upload into it.
        perform("/api/uploads", TestUsers.LIAM, newDocument(folder, "Nope", content))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("missing_permission"));
        // No entry at all: the folder doesn't exist as far as she can tell.
        perform("/api/uploads", TestUsers.NORA, newDocument(folder, "Nope", content)).andExpect(status().isNotFound());
        // Another tenant: same.
        perform("/api/uploads", TestUsers.GWEN, newDocument(folder, "Nope", content)).andExpect(status().isNotFound());
    }

    @Test
    void declaredFilesAreCheckedBeforeAnythingIsSigned() throws Exception {
        long folder = folderFor(TestUsers.ALICE, TestUsers.FRED);
        byte[] content = randomContent();

        Map<String, Object> html = newDocument(folder, "Page", content);
        html.put("mimeType", "text/html");
        perform("/api/uploads", TestUsers.FRED, html).andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("unsupported_type"))
                .andExpect(jsonPath("$.errors[0].field").value("mimeType"));

        Map<String, Object> huge = newDocument(folder, "Huge", content);
        huge.put("sizeBytes", 2 * 1024 * 1024); // the test limit is 1 MiB
        perform("/api/uploads", TestUsers.FRED, huge).andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("too_large"));

        Map<String, Object> badHash = newDocument(folder, "Bad hash", content);
        badHash.put("sha256", "not-a-hash");
        perform("/api/uploads", TestUsers.FRED, badHash).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors[0].field").value("sha256"));

        Map<String, Object> noTitle = newDocument(folder, "x", content);
        noTitle.remove("title");
        perform("/api/uploads", TestUsers.FRED, noTitle).andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.errors[0].field").value("title"));

        Map<String, Object> withParameters = newDocument(folder, "Notes", content);
        withParameters.put("mimeType", "Text/Plain; charset=UTF-8");
        withParameters.put("fileName", "C:\\Users\\fred\\notes.txt");
        JsonNode notes = upload(TestUsers.FRED, withParameters, content);
        assertThat(notes.get("versions").get(0).get("mimeType").asString()).isEqualTo("text/plain");
        assertThat(notes.get("versions").get(0).get("fileName").asString()).isEqualTo("notes.txt");
    }

    @Test
    void aNewVersionMustBeBasedOnTheLatestVersion() throws Exception {
        long folder = folderFor(TestUsers.ALICE, TestUsers.FRED);
        long id = createDocument(TestUsers.FRED, folder, "Handbook", randomContent()).get("id").asLong();

        byte[] second = randomContent();
        JsonNode v2 = upload(TestUsers.FRED, newVersion(id, 1, second), second);
        assertThat(v2.get("currentVersionNumber").asInt()).isEqualTo(2);
        assertThat(v2.get("versions").get(0).get("sha256").asString()).isEqualTo(sha256(second));
        assertThat(v2.get("versions").get(1).get("number").asInt()).isEqualTo(1);

        perform("/api/uploads", TestUsers.FRED, newVersion(id, 1, randomContent()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("stale_version"));
    }

    @Test
    void anUploadThatExpiredCantBeCompleted() throws Exception {
        long folder = folderFor(TestUsers.ALICE, TestUsers.FRED);
        byte[] content = randomContent();
        JsonNode started = startUpload(TestUsers.FRED, newDocument(folder, "Late", content));
        putFile(started, content);

        clock.advance(Duration.ofMinutes(16)); // upload URLs and uploads live 15 minutes
        complete(TestUsers.FRED, started).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("upload_expired"));
        assertThat(uploadStatus(started)).isEqualTo("EXPIRED");
    }

    private String uploadStatus(JsonNode started) {
        return superuser().sql("SELECT status FROM uploads WHERE id = CAST(:id AS uuid)")
                .param("id", started.get("uploadId").asString()).query(String.class).single();
    }

    private List<String> actionsInHistory(TestUsers.User user, long documentId) throws Exception {
        return get("/api/documents/" + documentId + "/history", user).valueStream()
                .map(event -> event.get("action").asString()).toList();
    }
}
