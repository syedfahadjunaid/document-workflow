package com.docflow.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.docflow.TestUsers;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatusCode;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import tools.jackson.databind.JsonNode;

/**
 * The index can always be rebuilt from Postgres: by an admin's command (a new index, filled while
 * searches keep reading the old one, then swapped in), and by itself when it has been lost.
 */
class SearchRebuildTests extends SearchTest {

    @Test
    void anAdminRebuildsTheIndexAndNothingIsLost() throws Exception {
        String word = word("rebuild");
        long folder = folderFor(TestUsers.ALICE, TestUsers.FRED);
        textDocument(TestUsers.FRED, folder, "Before the rebuild", "Contains " + word + ".");
        indexNow();
        String before = get("/api/search/index", TestUsers.ALICE).get("index").asString();
        String globexBefore = get("/api/search/index", TestUsers.GARY).get("index").asString();

        JsonNode rebuilt = post("/api/search/index/rebuild", TestUsers.ALICE, java.util.Map.of());

        String after = rebuilt.get("index").asString();
        assertThat(after).startsWith("docflow-docs-acme.").isNotEqualTo(before);
        assertThat(rebuilt.get("previousIndex").asString()).isEqualTo(before);
        assertThat(rebuilt.get("documents").asLong()).isPositive();
        assertThat(titles(search(TestUsers.FRED, word))).containsExactly("Before the rebuild");
        assertThat(indexExists(before)).as("the old index is deleted").isFalse();
        assertThat(get("/api/search/index", TestUsers.GARY).get("index").asString()).as("other tenants untouched")
                .isEqualTo(globexBefore);

        // The indexer writes to the new index from now on.
        textDocument(TestUsers.FRED, folder, "After the rebuild", "Also " + word + ".");
        indexNow();
        assertThat(titles(search(TestUsers.FRED, word))).containsExactlyInAnyOrder("Before the rebuild", "After the rebuild");
        JsonNode status = get("/api/search/index", TestUsers.ALICE);
        assertThat(status.get("index").asString()).isEqualTo(after);
        assertThat(status.get("documentsInIndex").asLong()).isEqualTo(status.get("documentsInDatabase").asLong());

        long audited = superuser().sql("""
                SELECT count(*) FROM audit_events
                WHERE tenant_id = 'acme' AND action = 'SEARCH_INDEX_REBUILT' AND entity_type = 'SEARCH_INDEX' AND entity_id = :index
                """).param("index", after).query(Long.class).single();
        assertThat(audited).isEqualTo(1);
    }

    @Test
    void onlyAdminsSeeTheIndexStatusOrRebuildIt() throws Exception {
        performGet("/api/search/index", TestUsers.FRED).andExpect(status().isForbidden());
        perform("/api/search/index/rebuild", TestUsers.FRED, java.util.Map.of()).andExpect(status().isForbidden());
        perform("/api/search/index/rebuild", TestUsers.AUDREY, java.util.Map.of()).andExpect(status().isForbidden());
    }

    @Test
    void aLostIndexIsRecreatedAndRefilledFromPostgres() throws Exception {
        String word = word("phoenix");
        long folder = folderFor(TestUsers.ALICE, TestUsers.FRED);
        textDocument(TestUsers.FRED, folder, "Survivor", "The " + word + " rises.");
        indexNow();
        String index = get("/api/search/index", TestUsers.ALICE).get("index").asString();

        // Someone deletes the index behind the API's back (or OpenSearch loses its volume).
        openSearchAdmin().delete().uri("/{index}", index).retrieve().toBodilessEntity();
        JsonNode meanwhile = read(mvc.perform(MockMvcRequestBuilders.get("/api/search").param("q", word)
                .with(TestUsers.FRED.bearer())).andExpect(status().isOk()));
        assertThat(meanwhile.get("total").asLong()).as("an empty new index, being filled").isZero();
        assertThat(meanwhile.get("pendingChanges").asLong()).as("every document queued again").isPositive();

        indexNow();
        assertThat(titles(search(TestUsers.FRED, word))).containsExactly("Survivor");
        assertThat(get("/api/search/index", TestUsers.ALICE).get("index").asString()).isNotEqualTo(index);
    }

    private boolean indexExists(String index) {
        return openSearchAdmin().head().uri("/{index}", index).exchange((request, response) -> response.getStatusCode())
                .isSameCodeAs(HttpStatusCode.valueOf(200));
    }
}
