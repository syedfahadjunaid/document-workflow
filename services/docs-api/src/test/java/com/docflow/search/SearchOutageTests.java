package com.docflow.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.docflow.TestUsers;
import com.docflow.documents.DocumentSnapshots;
import com.docflow.shared.CurrentTenant;
import com.docflow.shared.DocflowProperties;
import com.docflow.shared.Errors;
import com.docflow.shared.Tenants;
import com.docflow.storage.BlobStorage;
import java.net.URI;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * When OpenSearch or Tika are down: searches answer 503, and nothing queued is lost. The workers
 * keep the work and try again later, with growing pauses; a file Tika never answers for is given up
 * on after max-attempts (FAILED "gave_up"), and stays findable by its title.
 *
 * <p>The broken workers here are the real classes, wired to an address where nothing listens.
 */
class SearchOutageTests extends SearchTest {

    private static final URI NOTHING_LISTENS = URI.create("http://127.0.0.1:9");

    @Autowired
    private DocflowProperties props;

    @Autowired
    private JsonMapper jsonMapper;

    @Autowired
    private Tenants tenants;

    @Autowired
    private BlobTexts texts;

    @Autowired
    private BlobStorage storage;

    @Autowired
    private SearchIndexes indexes;

    @Autowired
    private DocumentSnapshots snapshots;

    @Test
    void anUnreachableOpenSearchIsA503AndQueuedDocumentsWait() throws Exception {
        OpenSearch down = new OpenSearch(RestClient.builder(), searchSettings(NOTHING_LISTENS, NOTHING_LISTENS), jsonMapper);
        assertThatThrownBy(() -> down.search("docflow-docs-acme", jsonMapper.createObjectNode()))
                .isInstanceOf(Errors.ServiceUnavailableException.class);

        long folder = folderFor(TestUsers.ALICE, TestUsers.FRED);
        String word = word("outage");
        indexNow(); // only this test's document is queued from here on
        long document = textDocument(TestUsers.FRED, folder, "Written during an outage", "About " + word + ".");
        extractor.extractPending();
        SearchIndexer broken = new SearchIndexer(tenants, queue, indexes, down, snapshots, texts, clock, props);
        assertThat(broken.indexPending()).isZero();

        JsonNode row = superuser()
                .sql("SELECT attempts, last_error, not_before > now() AS later FROM search_queue WHERE document_id = :id")
                .param("id", document).query((rs, n) -> json.createObjectNode()
                        .put("attempts", rs.getInt("attempts"))
                        .put("error", rs.getString("last_error"))
                        .put("later", rs.getBoolean("later")))
                .single();
        assertThat(row.get("attempts").asInt()).isEqualTo(1);
        assertThat(row.get("error").asString()).contains("isn't available");
        assertThat(row.get("later").asBoolean()).as("waits before the next attempt").isTrue();

        clock.advance(Duration.ofMinutes(1));
        indexNow();
        assertThat(titles(search(TestUsers.FRED, word))).containsExactly("Written during an outage");
    }

    @Test
    void aFileTikaNeverAnswersForIsGivenUpOnButStaysFindableByTitle() throws Exception {
        long folder = folderFor(TestUsers.ALICE, TestUsers.FRED);
        String marker = unique("Patience");
        indexNow(); // only this test's file is pending from here on
        long document = textDocument(TestUsers.FRED, folder, marker, "Text Tika will never see.");
        TextExtractor broken = new TextExtractor(tenants, texts, storage,
                new Tika(NOTHING_LISTENS, Duration.ofSeconds(5), 1000), clock, props);

        for (int attempt = 1; attempt < props.search().maxAttempts(); attempt++) {
            assertThat(broken.extractPending()).as("attempt %d fails", attempt).isZero();
            assertThat(searchStatus(TestUsers.FRED, document).get("textStatus").asString()).isEqualTo("PENDING");
            assertThat(broken.extractPending()).as("not again before the pause is over").isZero();
            clock.advance(Duration.ofHours(1));
        }
        assertThat(broken.extractPending()).as("the last attempt gives up").isEqualTo(1);

        JsonNode status = searchStatus(TestUsers.FRED, document);
        assertThat(status.get("textStatus").asString()).isEqualTo("FAILED");
        assertThat(status.get("failure").asString()).isEqualTo("gave_up");
        assertThat(CurrentTenant.callAs("acme", () -> queue.contains("acme", document))).isTrue();
        indexNow();
        assertThat(titles(search(TestUsers.FRED, marker))).containsExactly(marker);
    }

    private DocflowProperties.Search searchSettings(URI openSearch, URI tika) {
        DocflowProperties.Search real = props.search();
        return new DocflowProperties.Search(openSearch, real.username(), real.password(), Duration.ofSeconds(2), tika,
                real.extractionTimeout(), real.maxTextChars(), real.extractionInterval(), real.indexInterval(), real.lease(),
                real.maxAttempts());
    }
}
