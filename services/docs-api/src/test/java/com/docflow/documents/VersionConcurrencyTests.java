package com.docflow.documents;

import static org.assertj.core.api.Assertions.assertThat;

import com.docflow.IntegrationTest;
import com.docflow.TestUsers;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.JsonNode;

/**
 * Races that must end cleanly: exactly one winner, a 409 for the others, and a consistent
 * database (consecutive version numbers, every upload accounted for).
 */
class VersionConcurrencyTests extends IntegrationTest {

    @Test
    void twoNewVersionsBasedOnTheSameVersionCantBothWin() throws Exception {
        long folder = folderFor(TestUsers.ALICE, TestUsers.FRED);
        long id = createDocument(TestUsers.FRED, folder, "Contested", randomContent()).get("id").asLong();

        // Both start from version 1 (both pass the early check) and both upload their bytes...
        List<JsonNode> uploads = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            byte[] content = randomContent();
            JsonNode started = startUpload(TestUsers.FRED, newVersion(id, 1, content));
            assertThat(putFile(started, content)).isEqualTo(200);
            uploads.add(started);
        }

        // ...then complete at the same moment. The document row lock makes them take turns.
        List<Callable<MockHttpServletResponse>> tasks = uploads.stream()
                .<Callable<MockHttpServletResponse>>map(started -> () -> complete(TestUsers.FRED, started).andReturn().getResponse())
                .toList();
        List<Integer> statuses = race(tasks).stream().map(outcome -> ((MockHttpServletResponse) outcome).getStatus()).toList();

        assertThat(statuses).containsExactlyInAnyOrder(200, 409);
        JsonNode document = get("/api/documents/" + id, TestUsers.FRED);
        assertThat(document.get("currentVersionNumber").asInt()).isEqualTo(2);
        assertThat(document.get("versions").valueStream().map(v -> v.get("number").asInt()).toList()).containsExactly(2, 1);

        List<String> failureCodes = superuser().sql("""
                SELECT status || ':' || COALESCE(failure_code, '') FROM uploads WHERE document_id = :id ORDER BY status
                """).param("id", id).query(String.class).list();
        assertThat(failureCodes).containsExactly("COMPLETED:", "REJECTED:stale_version");
    }

    @Test
    void completingTheSameUploadTwiceAtOnceRecordsOneVersion() throws Exception {
        long folder = folderFor(TestUsers.ALICE, TestUsers.FRED);
        byte[] content = randomContent();
        JsonNode started = startUpload(TestUsers.FRED, newDocument(folder, "Double click", content));
        putFile(started, content);

        List<Callable<MockHttpServletResponse>> tasks = List.of(
                () -> complete(TestUsers.FRED, started).andReturn().getResponse(),
                () -> complete(TestUsers.FRED, started).andReturn().getResponse());
        List<Integer> statuses = race(tasks).stream().map(outcome -> ((MockHttpServletResponse) outcome).getStatus()).toList();

        // One verifies; the other is told it's in progress (409), or, if it came a moment later, gets
        // the finished document (200). Never two documents.
        assertThat(statuses).contains(200).allMatch(status -> status == 200 || status == 409);
        long versions = superuser().sql("SELECT count(*) FROM document_versions WHERE upload_id = CAST(:id AS uuid)")
                .param("id", started.get("uploadId").asString()).query(Long.class).single();
        assertThat(versions).isEqualTo(1);
    }
}
