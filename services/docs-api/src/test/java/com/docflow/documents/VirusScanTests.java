package com.docflow.documents;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.docflow.FakeClamd;
import com.docflow.IntegrationTest;
import com.docflow.TestUsers;
import com.docflow.documents.scanning.BackgroundScanJob;
import com.docflow.storage.BlobStorage;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/**
 * Every upload is scanned before it becomes a version; nothing unscanned gets in, not even while
 * the scanner is down; files stored before scanning existed are scanned in the background, and a
 * flagged one is quarantined. The test file is EICAR (see {@link FakeClamd}).
 */
class VirusScanTests extends IntegrationTest {

    @Autowired
    private BlobStorage storage;

    @Autowired
    private BackgroundScanJob backgroundScans;

    @Test
    void anInfectedUploadIsRefusedAndNothingIsStored() throws Exception {
        long folder = folderFor(TestUsers.ALICE, TestUsers.FRED);
        byte[] infected = FakeClamd.eicar();
        JsonNode started = startUpload(TestUsers.FRED, textFile(folder, "Invoice", infected));
        assertThat(putFile(started, infected)).isEqualTo(200);

        complete(TestUsers.FRED, started).andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("virus_found"))
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString(FakeClamd.SIGNATURE)));

        assertThat(storage.exists(BlobStorage.blobKey("acme", sha256(infected)))).as("never stored").isFalse();
        JsonNode rejected = superuser().sql("""
                SELECT row_to_json(e)::text FROM audit_events e
                WHERE tenant_id = 'acme' AND action = 'UPLOAD_REJECTED' AND entity_id = :upload
                """).param("upload", started.get("uploadId").asString()).query(String.class).single().transform(json::readTree);
        assertThat(rejected.get("details").get("code").asString()).isEqualTo("virus_found");
        assertThat(rejected.get("details").get("signature").asString()).isEqualTo(FakeClamd.SIGNATURE);
        complete(TestUsers.FRED, started).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("upload_rejected"));
    }

    @Test
    void whileTheScannerIsDownNothingIsAcceptedAndTheUploadCanBeCompletedLater() throws Exception {
        long folder = folderFor(TestUsers.ALICE, TestUsers.FRED);
        byte[] content = randomContent();
        JsonNode started = startUpload(TestUsers.FRED, newDocument(folder, "Contract", content));
        assertThat(putFile(started, content)).isEqualTo(200);

        clamd.goDown();
        complete(TestUsers.FRED, started).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("dependency_unavailable"));
        assertThat(storage.exists(BlobStorage.blobKey("acme", sha256(content)))).as("nothing accepted").isFalse();

        clamd.comeBack();
        JsonNode document = read(complete(TestUsers.FRED, started).andExpect(status().isOk()));
        JsonNode scan = document.get("versions").get(0).get("scan");
        assertThat(scan.get("status").asString()).isEqualTo("CLEAN");
    }

    @Test
    void aFileStoredBeforeScanningIsScannedInTheBackgroundAndQuarantinedIfFlagged() throws Exception {
        long folder = folderFor(TestUsers.ALICE, TestUsers.FRED);
        byte[] content = randomContent();
        long document = createDocument(TestUsers.FRED, folder, "Old upload", content).get("id").asLong();
        // As if it had been stored before scanning existed, and carried the test file all along.
        storage.put(BlobStorage.blobKey("acme", sha256(content)), FakeClamd.eicar());
        markNeverScanned(sha256(content));
        assertThat(versionScan(document).get("status").asString()).isEqualTo("PENDING");
        get("/api/documents/" + document + "/versions/1/download-url", TestUsers.FRED); // not judged yet: still served

        assertThat(backgroundScans.scanPending()).isPositive();

        JsonNode scan = versionScan(document);
        assertThat(scan.get("status").asString()).isEqualTo("INFECTED");
        assertThat(scan.get("signature").asString()).isEqualTo(FakeClamd.SIGNATURE);
        performGet("/api/documents/" + document + "/versions/1/download-url", TestUsers.FRED)
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("file_quarantined"));
        submitReview(TestUsers.FRED, document, "policy-review")
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("file_quarantined"));
        assertThat(get("/api/documents/" + document + "/history", TestUsers.FRED).get(0).get("action").asString())
                .isEqualTo("FILE_QUARANTINED");

        // The same content again, as another document: "already stored", but quarantined, so refused.
        JsonNode again = startUpload(TestUsers.FRED, newDocument(folder, "Copy of old upload", content));
        assertThat(again.get("alreadyStored").asBoolean()).isTrue();
        complete(TestUsers.FRED, again).andExpect(status().isUnprocessableContent()).andExpect(jsonPath("$.code").value("virus_found"));

        JsonNode summary = get("/api/scans", TestUsers.AUDREY);
        assertThat(summary.get("quarantined").valueStream().anyMatch(q -> q.get("documentId").asLong() == document)).isTrue();
        assertThat(summary.get("files").get("INFECTED").asLong()).isPositive();
        performGet("/api/scans", TestUsers.FRED).andExpect(status().isForbidden());
    }

    @Test
    void storedContentNeverScannedIsScannedWhenAnUploadReusesIt() throws Exception {
        long folder = folderFor(TestUsers.ALICE, TestUsers.FRED);
        byte[] content = randomContent();
        createDocument(TestUsers.FRED, folder, "First", content);
        markNeverScanned(sha256(content));

        JsonNode reused = createDocument(TestUsers.FRED, folder, "Second", content);
        assertThat(reused.get("versions").get(0).get("scan").get("status").asString()).isEqualTo("CLEAN");
    }

    @Test
    void theBackgroundScanWaitsWhileTheScannerIsDown() throws Exception {
        backgroundScans.scanPending(); // nothing older is left waiting
        long folder = folderFor(TestUsers.ALICE, TestUsers.FRED);
        byte[] content = randomContent();
        long document = createDocument(TestUsers.FRED, folder, "Waiting", content).get("id").asLong();
        markNeverScanned(sha256(content));

        clamd.goDown();
        assertThat(backgroundScans.scanPending()).isZero();
        assertThat(versionScan(document).get("status").asString()).isEqualTo("PENDING");
        long attempts = superuser().sql("SELECT attempts FROM blob_scans WHERE tenant_id = 'acme' AND sha256 = :sha")
                .param("sha", sha256(content)).query(Long.class).single();
        assertThat(attempts).isEqualTo(1);
    }

    @Test
    void aFileWhoseBytesRetentionDeletedIsNotWaitingForAScan() throws Exception {
        backgroundScans.scanPending(); // nothing older is left waiting
        long folder = folderFor(TestUsers.ALICE, TestUsers.FRED);
        byte[] content = randomContent();
        createDocument(TestUsers.FRED, folder, "Long gone", content);
        long waitingBefore = get("/api/scans", TestUsers.AUDREY).get("files").get("PENDING").asLong();

        // Never scanned, and its bytes deleted by retention (as on a stack upgraded to milestone 5).
        markNeverScanned(sha256(content));
        superuser().sql("INSERT INTO blob_purges (tenant_id, sha256, purged_at) VALUES ('acme', :sha, now())")
                .param("sha", sha256(content)).update();

        assertThat(backgroundScans.scanPending()).as("nothing to scan").isZero();
        assertThat(get("/api/scans", TestUsers.AUDREY).get("files").get("PENDING").asLong()).isEqualTo(waitingBefore);
    }

    private Map<String, Object> textFile(long folder, String title, byte[] content) {
        Map<String, Object> body = newDocument(folder, title, content);
        body.put("fileName", title + ".txt");
        body.put("mimeType", "text/plain");
        return body;
    }

    private void markNeverScanned(String sha256) {
        superuser().sql("""
                UPDATE blob_scans SET status = 'PENDING', engine = NULL, scanned_at = NULL WHERE tenant_id = 'acme' AND sha256 = :sha
                """).param("sha", sha256).update();
    }

    private JsonNode versionScan(long document) throws Exception {
        return get("/api/documents/" + document, TestUsers.FRED).get("versions").get(0).get("scan");
    }
}
