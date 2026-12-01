package com.docflow.documents;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.docflow.IntegrationTest;
import com.docflow.TestUsers;
import java.net.URI;
import java.net.http.HttpResponse;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import tools.jackson.databind.JsonNode;

/** Downloads: a short-lived signed URL straight to the store, recorded in the audit trail. */
class DownloadTests extends IntegrationTest {

    @Test
    void aReaderGetsTheExactBytesAsANamedAttachment() throws Exception {
        long folder = folderFor(TestUsers.ALICE, TestUsers.FRED);
        setAcl(TestUsers.ALICE, folder, true, List.of(entry("USER", "fred", "EDIT"), entry("GROUP", "legal", "VIEW")));
        byte[] content = randomContent();
        long id = createDocument(TestUsers.FRED, folder, "Réglement intérieur", content).get("id").asLong();

        JsonNode link = get("/api/documents/" + id + "/versions/1/download-url", TestUsers.LIAM);
        HttpResponse<byte[]> download = fetch(URI.create(link.get("url").asString()));

        assertThat(download.statusCode()).isEqualTo(200);
        assertThat(download.body()).isEqualTo(content);
        assertThat(download.headers().firstValue("Content-Type")).contains("application/pdf");
        assertThat(download.headers().firstValue("Content-Disposition").orElseThrow())
                .startsWith("attachment;")
                .contains("filename*=UTF-8''R%C3%A9glement%20int%C3%A9rieur.pdf");

        JsonNode event = get("/api/documents/" + id + "/history", TestUsers.LIAM).get(0);
        assertThat(event.get("action").asString()).isEqualTo("VERSION_DOWNLOADED");
        assertThat(event.get("actor").asString()).isEqualTo("liam");
        assertThat(event.get("details").get("number").asInt()).isEqualTo(1);
    }

    @Test
    void browsersAreRedirectedToTheSignedUrlWhichIsNeverCached() throws Exception {
        long folder = folderFor(TestUsers.ALICE, TestUsers.FRED);
        long id = createDocument(TestUsers.FRED, folder, "Manual", randomContent()).get("id").asLong();

        mvc.perform(MockMvcRequestBuilders.get("/api/documents/" + id + "/versions/1/download").with(TestUsers.FRED.session()))
                .andExpect(status().isFound())
                .andExpect(header().string("Location", org.hamcrest.Matchers.containsString("/docflow-blobs/acme/blobs/")))
                .andExpect(header().string("Location", org.hamcrest.Matchers.containsString("X-Amz-Signature=")))
                .andExpect(header().string("Cache-Control", "no-store"));
    }

    @Test
    void onlyReadersOfTheFolderCanDownload() throws Exception {
        long folder = folderFor(TestUsers.ALICE, TestUsers.FRED);
        long id = createDocument(TestUsers.FRED, folder, "Private", randomContent()).get("id").asLong();

        performGet("/api/documents/" + id + "/versions/1/download-url", TestUsers.LIAM).andExpect(status().isNotFound());
        performGet("/api/documents/" + id + "/versions/1/download-url", TestUsers.GARY).andExpect(status().isNotFound());
        performGet("/api/documents/" + id + "/versions/9/download-url", TestUsers.FRED).andExpect(status().isNotFound());
    }

    @Test
    void oldVersionsStayDownloadable() throws Exception {
        long folder = folderFor(TestUsers.ALICE, TestUsers.FRED);
        byte[] first = randomContent();
        long id = createDocument(TestUsers.FRED, folder, "Evolving", first).get("id").asLong();
        byte[] second = randomContent();
        upload(TestUsers.FRED, newVersion(id, 1, second), second);

        JsonNode v1 = get("/api/documents/" + id + "/versions/1/download-url", TestUsers.FRED);
        JsonNode v2 = get("/api/documents/" + id + "/versions/2/download-url", TestUsers.FRED);
        assertThat(fetch(URI.create(v1.get("url").asString())).body()).isEqualTo(first);
        assertThat(fetch(URI.create(v2.get("url").asString())).body()).isEqualTo(second);
    }
}
