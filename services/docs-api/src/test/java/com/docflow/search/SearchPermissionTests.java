package com.docflow.search;

import static org.assertj.core.api.Assertions.assertThat;

import com.docflow.TestUsers;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * The plan's search-permission test: a document the reader may not see never shows up, not in the
 * results, not in a highlighted snippet, not in the total and not in the counts per status. And
 * because permissions are applied at search time (not stored in the index), an access-list change
 * applies to the very next search, without re-indexing anything.
 */
class SearchPermissionTests extends SearchTest {

    @Test
    void aForbiddenDocumentNeverShowsInResultsSnippetsOrCounts() throws Exception {
        String word = word("quokka");
        String secretWord = word("wombat");
        long open = folderFor(TestUsers.ALICE, TestUsers.FRED);
        setAcl(TestUsers.ALICE, open, true, List.of(entry("USER", "fred", "EDIT"), entry("GROUP", "legal", "VIEW")));
        long closed = folderFor(TestUsers.ALICE, TestUsers.FRED);
        textDocument(TestUsers.FRED, open, "Travel rules", "The " + word + " allowance is 50 EUR per day.");
        textDocument(TestUsers.FRED, closed, "Board memo", "The " + word + " budget is secret. Also " + secretWord + ".");
        indexNow();

        JsonNode liam = search(TestUsers.LIAM, word);
        assertThat(titles(liam)).containsExactly("Travel rules");
        assertThat(liam.get("total").asLong()).isEqualTo(1);
        assertThat(liam.get("statusCounts").get("DRAFT").asLong()).isEqualTo(1);
        assertThat(matches(liam)).containsOnly(word);
        assertThat(joined(liam.get("hits").get(0).get("snippets").get(0))).doesNotContain("secret");

        // A word only the forbidden document contains: nothing at all, not even a count.
        JsonNode nothing = search(TestUsers.LIAM, secretWord);
        assertThat(nothing.get("total").asLong()).isZero();
        assertThat(nothing.get("hits")).isEmpty();
        assertThat(nothing.get("statusCounts").valueStream().mapToLong(JsonNode::asLong).sum()).isZero();

        assertThat(search(TestUsers.FRED, word).get("total").asLong()).as("the author sees both").isEqualTo(2);
        assertThat(search(TestUsers.ALICE, word).get("total").asLong()).as("tenant admin").isEqualTo(2);
        assertThat(search(TestUsers.NORA, word).get("total").asLong()).as("no folder access at all").isZero();
        assertThat(search(TestUsers.GARY, word).get("total").asLong()).as("another tenant's admin").isZero();
    }

    @Test
    void anAccessListChangeAppliesToTheNextSearchWithoutReindexing() throws Exception {
        String word = word("platypus");
        long folder = folderFor(TestUsers.ALICE, TestUsers.FRED);
        textDocument(TestUsers.FRED, folder, "Merger notes", "Notes on the " + word + " merger.");
        indexNow();
        assertThat(search(TestUsers.LIAM, word).get("total").asLong()).isZero();

        setAcl(TestUsers.ALICE, folder, true, List.of(entry("USER", "fred", "EDIT"), entry("GROUP", "legal", "VIEW")));
        assertThat(titles(search(TestUsers.LIAM, word))).as("granted: found at once").containsExactly("Merger notes");

        setAcl(TestUsers.ALICE, folder, true, List.of(entry("USER", "fred", "EDIT")));
        assertThat(search(TestUsers.LIAM, word).get("total").asLong()).as("revoked: gone at once").isZero();
    }

    @Test
    void aFolderWithInheritanceOffHidesItsDocumentsFromSearchToo() throws Exception {
        String word = word("echidna");
        long parent = folderFor(TestUsers.ALICE, TestUsers.FRED);
        setAcl(TestUsers.ALICE, parent, true, List.of(entry("USER", "fred", "EDIT"), entry("GROUP", "legal", "VIEW")));
        long walled = subfolder(TestUsers.ALICE, parent, unique("Walled-"));
        setAcl(TestUsers.ALICE, walled, false, List.of(entry("USER", "fred", "EDIT")));
        textDocument(TestUsers.FRED, parent, "Public policy", "About the " + word + ".");
        textDocument(TestUsers.FRED, walled, "Walled policy", "Also about the " + word + ".");
        indexNow();

        assertThat(titles(search(TestUsers.LIAM, word))).containsExactly("Public policy");
        assertThat(titles(search(TestUsers.FRED, word))).containsExactlyInAnyOrder("Public policy", "Walled policy");
    }
}
