package com.docflow.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.docflow.SampleFiles;
import com.docflow.TestUsers;
import com.docflow.shared.CurrentTenant;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import tools.jackson.databind.JsonNode;

/**
 * From upload to search result: Tika reads the text of real PDF, Word and text files; every change
 * to a document reaches the index; snippets come back as plain text segments.
 */
class SearchIndexingTests extends SearchTest {

    @Test
    void theTextOfPdfWordAndPlainTextFilesIsSearchable() throws Exception {
        String inPdf = word("pdfword");
        String inWord = word("docxword");
        String inText = word("txtword");
        long folder = folderFor(TestUsers.ALICE, TestUsers.FRED);
        long pdf = createFile(TestUsers.FRED, folder, "Expense policy", "expenses.pdf", "application/pdf",
                SampleFiles.pdf("Expense policy", "Receipts above 25 EUR, " + inPdf + " included."));
        long docx = createFile(TestUsers.FRED, folder, "Leave policy", "leave.docx",
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                SampleFiles.docx("Leave policy", "Twenty-five days of leave, " + inWord + " days extra."));
        long txt = textDocument(TestUsers.FRED, folder, "Remote work", "Remote work is fine, " + inText + " excepted.");
        assertThat(searchStatus(TestUsers.FRED, pdf).get("textStatus").asString()).as("before extraction").isEqualTo("PENDING");

        indexNow();

        assertThat(titles(search(TestUsers.FRED, inPdf))).containsExactly("Expense policy");
        assertThat(titles(search(TestUsers.FRED, inWord))).containsExactly("Leave policy");
        assertThat(titles(search(TestUsers.FRED, inText))).containsExactly("Remote work");
        for (long document : List.of(pdf, docx, txt)) {
            JsonNode status = searchStatus(TestUsers.FRED, document);
            assertThat(status.get("textStatus").asString()).isEqualTo("DONE");
            assertThat(status.get("characters").asInt()).isPositive();
            assertThat(status.get("indexPending").asBoolean()).isFalse();
        }
        // Stemming: "receipt" finds "Receipts"; all words must match.
        assertThat(titles(search(TestUsers.FRED, "receipt " + inPdf))).containsExactly("Expense policy");
        assertThat(search(TestUsers.FRED, "receipt " + inWord).get("total").asLong()).isZero();
    }

    @Test
    void imagesHaveNoTextBrokenFilesAreUnreadableAndBothAreFoundByTitle() throws Exception {
        String marker = unique("Unreadable");
        long folder = folderFor(TestUsers.ALICE, TestUsers.FRED);
        long image = createFile(TestUsers.FRED, folder, marker + " photo", "photo.png", "image/png", SampleFiles.png());
        byte[] broken = ("%PDF-1.4 not really a PDF " + marker + "\u0000\u0001\u0002").repeat(5).getBytes(StandardCharsets.ISO_8859_1);
        long pdf = createFile(TestUsers.FRED, folder, marker + " scan", "scan.pdf", "application/pdf", broken);
        indexNow();

        assertThat(searchStatus(TestUsers.FRED, image).get("textStatus").asString()).isEqualTo("EMPTY");
        JsonNode unreadable = searchStatus(TestUsers.FRED, pdf);
        assertThat(unreadable.get("textStatus").asString()).isEqualTo("FAILED");
        assertThat(unreadable.get("failure").asString()).isEqualTo("unreadable");
        JsonNode byTitle = search(TestUsers.FRED, marker);
        assertThat(titles(byTitle)).containsExactlyInAnyOrder(marker + " photo", marker + " scan");
        assertThat(byTitle.get("hits").valueStream().map(hit -> hit.get("textStatus").asString()))
                .containsExactlyInAnyOrder("EMPTY", "FAILED");
    }

    @Test
    void renamingNewVersionsArchivingAndRestoringAllReachTheIndex() throws Exception {
        String before = word("before");
        String after = word("after");
        String titleWord = word("title");
        long folder = folderFor(TestUsers.ALICE, TestUsers.FRED);
        long document = textDocument(TestUsers.FRED, folder, "Draft " + titleWord, "First text: " + before + ".");
        indexNow();
        assertThat(titles(search(TestUsers.FRED, before))).containsExactly("Draft " + titleWord);

        long version = get("/api/documents/" + document, TestUsers.FRED).get("version").asLong();
        performPut("/api/documents/" + document, TestUsers.FRED, Map.of("title", "Final " + titleWord, "version", version))
                .andExpect(status().isOk());
        textVersion(TestUsers.FRED, document, 1, "Second text: " + after + ".");
        assertThat(searchStatus(TestUsers.FRED, document).get("indexPending").asBoolean()).as("not indexed yet").isTrue();
        indexNow();

        assertThat(search(TestUsers.FRED, before).get("total").asLong()).as("the old version's text").isZero();
        JsonNode found = search(TestUsers.FRED, after);
        assertThat(titles(found)).containsExactly("Final " + titleWord);
        assertThat(found.get("hits").get(0).get("versionNumber").asInt()).isEqualTo(2);

        act(document, "archive");
        indexNow();
        assertThat(search(TestUsers.FRED, titleWord).get("total").asLong()).as("archived documents aren't searched").isZero();

        act(document, "restore");
        indexNow();
        assertThat(titles(search(TestUsers.FRED, titleWord))).containsExactly("Final " + titleWord);
    }

    @Test
    void snippetsArePlainTextSegmentsNeverHtml() throws Exception {
        String word = word("marker");
        long folder = folderFor(TestUsers.ALICE, TestUsers.FRED);
        String text = "Before <b>bold</b> and <script>alert(1)</script> then " + word + " and a fake highlight.";
        textDocument(TestUsers.FRED, folder, "Markup " + word, text);
        indexNow();

        JsonNode hit = search(TestUsers.FRED, word).get("hits").get(0);
        String snippet = joined(hit.get("snippets").get(0));
        assertThat(snippet).contains("<script>alert(1)</script>").contains("a fake highlight.").doesNotContain("");
        assertThat(hit.get("snippets").get(0).valueStream().filter(s -> s.get("match").asBoolean()).map(s -> s.get("text").asString()))
                .containsExactly(word);
        assertThat(hit.get("titleSegments").valueStream().filter(s -> s.get("match").asBoolean()).map(s -> s.get("text").asString()))
                .containsExactly(word);
    }

    @Test
    void accentsAndNonLatinTextSurviveTheTripToTheIndex() throws Exception {
        String word = word("unicode");
        long folder = folderFor(TestUsers.ALICE, TestUsers.FRED);
        textDocument(TestUsers.FRED, folder, "Réglement intérieur " + word, "Le café coûte 2 € à la façade de 東京, " + word + ".");
        indexNow();

        JsonNode hit = search(TestUsers.FRED, "reglement cafe " + word).get("hits").get(0); // accents folded
        assertThat(hit.get("title").asString()).isEqualTo("Réglement intérieur " + word);
        assertThat(joined(hit.get("snippets").get(0))).contains("café coûte 2 € à la façade de 東京");
    }

    @Test
    void aChangeMadeWhileTheDocumentIsBeingIndexedIsNotLost() throws Exception {
        String word = word("race");
        long folder = folderFor(TestUsers.ALICE, TestUsers.FRED);
        long document = textDocument(TestUsers.FRED, folder, "Old " + word, "Some text.");
        indexNow();
        long version = get("/api/documents/" + document, TestUsers.FRED).get("version").asLong();
        performPut("/api/documents/" + document, TestUsers.FRED, Map.of("title", "Middle " + word, "version", version))
                .andExpect(status().isOk());

        // The indexer claims the document (and would now read "Middle")...
        Instant now = clock.instant();
        List<SearchQueue.Claimed> claimed = CurrentTenant.callAs("acme",
                () -> queue.claim("acme", 1000, now, now.plusSeconds(300)));
        SearchQueue.Claimed mine = claimed.stream().filter(c -> c.documentId() == document).findFirst().orElseThrow();
        List<SearchQueue.Claimed> others = claimed.stream().filter(c -> c != mine).toList();
        CurrentTenant.runAs("acme", () -> queue.release("acme", others)); // not this test's business
        // ...meanwhile the document is renamed again...
        version = get("/api/documents/" + document, TestUsers.FRED).get("version").asLong();
        performPut("/api/documents/" + document, TestUsers.FRED, Map.of("title", "New " + word, "version", version))
                .andExpect(status().isOk());
        // ...and the indexer reports "indexed" for what it claimed.
        CurrentTenant.runAs("acme", () -> queue.indexed("acme", List.of(mine)));

        assertThat(CurrentTenant.callAs("acme", () -> queue.contains("acme", mine.documentId())))
                .as("still queued: the newer change isn't in the index").isTrue();
        indexNow();
        assertThat(titles(search(TestUsers.FRED, word))).containsExactly("New " + word);
    }

    @Test
    void badSearchRequestsAreRefused() throws Exception {
        mvc.perform(MockMvcRequestBuilders.get("/api/search").param("q", "x".repeat(201)).with(TestUsers.FRED.bearer()))
                .andExpect(status().isUnprocessableContent()).andExpect(jsonPath("$.code").value("query_too_long"));
        mvc.perform(MockMvcRequestBuilders.get("/api/search").param("size", "0").with(TestUsers.FRED.bearer()))
                .andExpect(status().isUnprocessableContent()).andExpect(jsonPath("$.code").value("invalid_page_size"));
        mvc.perform(MockMvcRequestBuilders.get("/api/search").param("page", "50").param("size", "20").with(TestUsers.FRED.bearer()))
                .andExpect(status().isUnprocessableContent()).andExpect(jsonPath("$.code").value("page_out_of_range"));
    }

    @Test
    void aDocumentsSearchStatusIsOnlyForThoseWhoMaySeeIt() throws Exception {
        long folder = folderFor(TestUsers.ALICE, TestUsers.FRED);
        long document = textDocument(TestUsers.FRED, folder, "Private", "Nothing to see.");
        performGet("/api/documents/" + document + "/search-status", TestUsers.LIAM).andExpect(status().isNotFound());
        performGet("/api/documents/" + document + "/search-status", TestUsers.GARY).andExpect(status().isNotFound());
    }

    @Test
    void theStatusFilterNarrowsTheHitsButNotTheCounts() throws Exception {
        String word = word("facet");
        long folder = folderFor(TestUsers.ALICE, TestUsers.FRED);
        textDocument(TestUsers.FRED, folder, "Draft one", "About " + word + ".");
        long archived = textDocument(TestUsers.FRED, folder, "Archived one", "About " + word + " too.");
        long other = textDocument(TestUsers.FRED, folder, "Draft two", "Also " + word + ".");
        act(archived, "archive");
        submitForReview(other);
        indexNow();

        JsonNode all = search(TestUsers.FRED, word);
        assertThat(all.get("total").asLong()).as("results: %s", all).isEqualTo(2);
        assertThat(all.get("statusCounts").get("DRAFT").asLong()).isEqualTo(1);
        assertThat(all.get("statusCounts").get("IN_REVIEW").asLong()).isEqualTo(1);
        assertThat(all.get("statusCounts").has("ARCHIVED")).isFalse();

        JsonNode inReview = search(TestUsers.FRED, Map.of("q", word, "status", "IN_REVIEW"));
        assertThat(titles(inReview)).containsExactly("Draft two");
        assertThat(inReview.get("statusCounts").get("DRAFT").asLong()).as("counts ignore the status filter").isEqualTo(1);
    }

    @Test
    void onlyFilesTheVirusScannerPassedAreReadAndAQuarantinedFilesTextIsDropped() throws Exception {
        long folder = folderFor(TestUsers.ALICE, TestUsers.FRED);
        String waiting = word("unscanned");
        String flagged = word("flagged");
        long older = textDocument(TestUsers.FRED, folder, "Never scanned", "About " + waiting + ".");
        long document = textDocument(TestUsers.FRED, folder, "Flagged later", "About " + flagged + ".");
        String olderFile = get("/api/documents/" + older, TestUsers.FRED).get("versions").get(0).get("sha256").asString();
        String flaggedFile = get("/api/documents/" + document, TestUsers.FRED).get("versions").get(0).get("sha256").asString();
        // As if it had been stored before scanning existed: Tika doesn't get it until ClamAV has passed it.
        setScan(olderFile, "status = 'PENDING', engine = NULL, scanned_at = NULL");
        indexNow();
        assertThat(searchStatus(TestUsers.FRED, older).get("textStatus").asString()).isEqualTo("PENDING");
        assertThat(titles(search(TestUsers.FRED, flagged))).containsExactly("Flagged later");

        // The background scan flags the second file: its text goes, the document stays findable by title.
        setScan(flaggedFile, "status = 'INFECTED', signature = 'Eicar-Test-Signature', engine = 'test', scanned_at = now()");
        JsonNode status = searchStatus(TestUsers.FRED, document);
        assertThat(status.get("textStatus").asString()).isEqualTo("FAILED");
        assertThat(status.get("failure").asString()).isEqualTo("quarantined");
        indexNow();
        assertThat(search(TestUsers.FRED, flagged).get("total").asLong()).isZero();
        assertThat(titles(search(TestUsers.FRED, "Flagged later"))).contains("Flagged later");

        setScan(olderFile, "status = 'CLEAN', engine = 'test', scanned_at = now()");
        indexNow();
        assertThat(titles(search(TestUsers.FRED, waiting))).containsExactly("Never scanned");
    }

    private void setScan(String sha256, String assignments) {
        superuser().sql("UPDATE blob_scans SET " + assignments + " WHERE tenant_id = 'acme' AND sha256 = :sha")
                .param("sha", sha256).update();
    }

    private void act(long document, String action) throws Exception {
        long version = get("/api/documents/" + document, TestUsers.FRED).get("version").asLong();
        perform("/api/documents/" + document + "/actions/" + action, TestUsers.FRED, Map.of("version", version))
                .andExpect(status().isOk());
    }

    private void submitForReview(long document) throws Exception {
        submitReview(TestUsers.FRED, document, "policy-review").andExpect(status().is2xxSuccessful());
    }
}
