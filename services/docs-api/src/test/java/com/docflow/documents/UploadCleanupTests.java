package com.docflow.documents;

import static org.assertj.core.api.Assertions.assertThat;

import com.docflow.IntegrationTest;
import com.docflow.TestUsers;
import com.docflow.storage.BlobStorage;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/** The background job that expires abandoned uploads, run by hand with a moved clock. */
class UploadCleanupTests extends IntegrationTest {

    @Autowired
    UploadCleanupJob job;

    @Autowired
    BlobStorage storage;

    @Test
    void abandonedUploadsExpireAndTheirStagedFilesAreDeleted() throws Exception {
        long folder = folderFor(TestUsers.ALICE, TestUsers.FRED);
        byte[] content = randomContent();
        JsonNode started = startUpload(TestUsers.FRED, newDocument(folder, "Abandoned", content));
        putFile(started, content);
        String stagingKey = "acme/staging/" + started.get("uploadId").asString();
        assertThat(storage.exists(stagingKey)).isTrue();

        clock.advance(Duration.ofMinutes(10));
        job.expireAbandonedUploads();
        assertThat(status(started)).as("not expired yet").isEqualTo("PENDING");

        clock.advance(Duration.ofMinutes(6));
        assertThat(job.expireAbandonedUploads()).isGreaterThanOrEqualTo(1);

        assertThat(status(started)).isEqualTo("EXPIRED");
        assertThat(storage.exists(stagingKey)).isFalse();
        String actor = superuser().sql("SELECT actor FROM audit_events WHERE entity_id = :id AND action = 'UPLOAD_EXPIRED'")
                .param("id", started.get("uploadId").asString()).query(String.class).single();
        assertThat(actor).isEqualTo("system");
    }

    @Test
    void anUploadBeingVerifiedGetsAGracePeriod() throws Exception {
        long folder = folderFor(TestUsers.ALICE, TestUsers.FRED);
        JsonNode started = startUpload(TestUsers.FRED, newDocument(folder, "Slow check", randomContent()));
        // As if an API instance claimed it and is still reading the file (or died doing so).
        superuser().sql("UPDATE uploads SET status = 'VERIFYING' WHERE id = CAST(:id AS uuid)")
                .param("id", started.get("uploadId").asString()).update();

        clock.advance(Duration.ofMinutes(20)); // past expiry, within the 10-minute grace
        job.expireAbandonedUploads();
        assertThat(status(started)).isEqualTo("VERIFYING");

        clock.advance(Duration.ofMinutes(10)); // past the grace: the claimer is presumed dead
        job.expireAbandonedUploads();
        assertThat(status(started)).isEqualTo("EXPIRED");
    }

    @Test
    void finishedUploadsAreLeftAlone() throws Exception {
        long folder = folderFor(TestUsers.ALICE, TestUsers.FRED);
        byte[] content = randomContent();
        JsonNode started = startUpload(TestUsers.FRED, newDocument(folder, "Done", content));
        putFile(started, content);
        complete(TestUsers.FRED, started);

        clock.advance(Duration.ofDays(1));
        job.expireAbandonedUploads();
        assertThat(status(started)).isEqualTo("COMPLETED");
    }

    private String status(JsonNode started) {
        return superuser().sql("SELECT status FROM uploads WHERE id = CAST(:id AS uuid)")
                .param("id", started.get("uploadId").asString()).query(String.class).single();
    }
}
