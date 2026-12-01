package com.docflow.search;

import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.docflow.IntegrationTest;
import com.docflow.TestUsers;
import com.docflow.TestcontainersConfiguration;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;

/**
 * Helpers for search tests. The background jobs don't run by themselves in tests: {@link #indexNow}
 * runs text extraction and indexing until there is nothing left, so a test decides exactly when
 * the index catches up.
 */
abstract class SearchTest extends IntegrationTest {

    @Autowired
    protected TextExtractor extractor;

    @Autowired
    protected SearchIndexer indexer;

    @Autowired
    protected SearchQueue queue;

    @Autowired
    protected TestcontainersConfiguration.OpenSearchContainer openSearchContainer;

    /** Extracts and indexes everything that is due (other tests' documents too), until nothing is left. */
    protected void indexNow() {
        for (int round = 0; round < 200; round++) {
            int extracted = extractor.extractPending();
            int indexed = indexer.indexPending();
            if (extracted == 0 && indexed == 0) {
                return;
            }
        }
        throw new AssertionError("Extraction and indexing didn't finish");
    }

    protected JsonNode search(TestUsers.User user, String text) throws Exception {
        return search(user, Map.of("q", text));
    }

    protected JsonNode search(TestUsers.User user, Map<String, String> params) throws Exception {
        MockHttpServletRequestBuilder request = MockMvcRequestBuilders.get("/api/search").with(user.bearer());
        params.forEach((name, value) -> request.param(name, value));
        return read(mvc.perform(request).andExpect(status().isOk()));
    }

    protected static List<String> titles(JsonNode results) {
        return results.get("hits").valueStream().map(hit -> hit.get("title").asString()).toList();
    }

    /** The matched words of every snippet of every hit. */
    protected static List<String> matches(JsonNode results) {
        return results.get("hits").valueStream()
                .flatMap(hit -> hit.get("snippets").valueStream())
                .flatMap(JsonNode::valueStream)
                .filter(segment -> segment.get("match").asBoolean())
                .map(segment -> segment.get("text").asString())
                .toList();
    }

    /** A snippet put back together from its segments. */
    protected static String joined(JsonNode snippet) {
        StringBuilder text = new StringBuilder();
        snippet.valueStream().forEach(segment -> text.append(segment.get("text").asString()));
        return text.toString();
    }

    /** Uploads a file of any type as a new document; returns the document id. */
    protected long createFile(TestUsers.User user, long folderId, String title, String fileName, String mimeType, byte[] content)
            throws Exception {
        Map<String, Object> body = newDocument(folderId, title, content);
        body.put("fileName", fileName);
        body.put("mimeType", mimeType);
        return upload(user, body, content).get("id").asLong();
    }

    /** Uploads a plain-text file as a new document; returns the document id. */
    protected long textDocument(TestUsers.User user, long folderId, String title, String text) throws Exception {
        return createFile(user, folderId, title, title + ".txt", "text/plain", text.getBytes(StandardCharsets.UTF_8));
    }

    /** Uploads a plain-text file as the document's next version. */
    protected void textVersion(TestUsers.User user, long documentId, int basedOn, String text) throws Exception {
        byte[] content = text.getBytes(StandardCharsets.UTF_8);
        Map<String, Object> body = newVersion(documentId, basedOn, content);
        body.put("fileName", "v" + (basedOn + 1) + ".txt");
        body.put("mimeType", "text/plain");
        upload(user, body, content);
    }

    protected JsonNode searchStatus(TestUsers.User user, long documentId) throws Exception {
        return get("/api/documents/" + documentId + "/search-status", user);
    }

    /** OpenSearch as its admin, for looking behind the API's back (and breaking things on purpose). */
    protected RestClient openSearchAdmin() {
        return RestClient.builder().baseUrl(openSearchContainer.url())
                .defaultHeaders(headers -> headers.setBasicAuth("admin", TestcontainersConfiguration.OPENSEARCH_ADMIN_PASSWORD))
                .build();
    }

    /** A word no other test uses (lower case, so it reads like a word in snippets). */
    protected static String word(String prefix) {
        return unique(prefix).toLowerCase(java.util.Locale.ROOT);
    }
}
