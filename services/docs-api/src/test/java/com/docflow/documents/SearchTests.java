package com.docflow.documents;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.docflow.IntegrationTest;
import com.docflow.TestUsers;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import tools.jackson.databind.JsonNode;

/**
 * Title search across folders. The permission filter is inside the query (only folders the
 * reader can see), so a forbidden document never shows up, not in the results and not in the count.
 */
class SearchTests extends IntegrationTest {

    @Test
    void searchOnlyEverReturnsDocumentsFromFoldersTheReaderCanSee() throws Exception {
        String marker = unique("Zebra");
        long open = folderFor(TestUsers.ALICE, TestUsers.FRED);
        setAcl(TestUsers.ALICE, open, true, List.of(entry("USER", "fred", "EDIT"), entry("GROUP", "legal", "VIEW")));
        long closed = folderFor(TestUsers.ALICE, TestUsers.FRED);
        createDocument(TestUsers.FRED, open, marker + " visible", randomContent());
        createDocument(TestUsers.FRED, closed, marker + " secret", randomContent());

        assertThat(titles(TestUsers.FRED, marker)).containsExactlyInAnyOrder(marker + " visible", marker + " secret");
        assertThat(titles(TestUsers.LIAM, marker)).containsExactly(marker + " visible");
        assertThat(titles(TestUsers.NORA, marker)).isEmpty();
        assertThat(titles(TestUsers.GARY, marker)).as("another tenant").isEmpty();
        assertThat(titles(TestUsers.ALICE, marker)).as("tenant admin").hasSize(2);
    }

    @Test
    void wildcardsInTheSearchTextAreTakenLiterally() throws Exception {
        String marker = unique("Pct");
        long folder = folderFor(TestUsers.ALICE, TestUsers.FRED);
        createDocument(TestUsers.FRED, folder, marker + " 100% done", randomContent());
        createDocument(TestUsers.FRED, folder, marker + " 1000 done", randomContent());

        assertThat(titles(TestUsers.FRED, marker + " 100%")).containsExactly(marker + " 100% done");
        assertThat(titles(TestUsers.FRED, marker + " 10_0")).isEmpty();
    }

    private List<String> titles(TestUsers.User user, String text) throws Exception {
        // param() lets MockMvc encode the query itself (a pre-encoded URL would be encoded twice).
        JsonNode results = read(mvc.perform(MockMvcRequestBuilders.get("/api/documents")
                .param("q", text).param("limit", "100").with(user.bearer())).andExpect(status().isOk()));
        return results.valueStream().map(result -> result.get("title").asString()).toList();
    }
}
