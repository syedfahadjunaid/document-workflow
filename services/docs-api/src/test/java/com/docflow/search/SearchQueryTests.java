package com.docflow.search;

import static org.assertj.core.api.Assertions.assertThat;

import com.docflow.documents.DocumentStatus;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** The query the API sends to OpenSearch, and how highlights come back (plain unit tests, no Spring). */
class SearchQueryTests {

    @Test
    void thePermissionFilterIsInsideTheQueryNotAppliedAfterwards() {
        JsonNode query = SearchQuery.build("acme", List.of(3L, 7L), "per diem", DocumentStatus.PUBLISHED, 0, 20);

        JsonNode filter = query.at("/query/bool/filter");
        assertThat(filter.get(0).at("/term/tenantId").asString()).isEqualTo("acme");
        assertThat(filter.get(1).at("/terms/folderId").valueStream().map(JsonNode::asLong)).containsExactly(3L, 7L);
        assertThat(query.at("/query/bool/must_not/0/term/status").asString()).isEqualTo("ARCHIVED");
        // The status chip is a post_filter: hits narrow, the per-status counts (aggs) don't.
        assertThat(query.at("/post_filter/term/status").asString()).isEqualTo("PUBLISHED");
        assertThat(query.at("/post_filter").toString()).doesNotContain("folderId");
        assertThat(query.at("/aggs/statuses/terms/field").asString()).isEqualTo("status");
        assertThat(query.at("/query/bool/must/0/simple_query_string/default_operator").asString()).isEqualTo("and");
        assertThat(query.at("/_source/excludes/0").asString()).isEqualTo("content");
    }

    @Test
    void aBlankSearchListsEverythingNewestFirst() {
        JsonNode query = SearchQuery.build("acme", List.of(1L), "  ", null, 40, 20);
        assertThat(query.at("/query/bool/must/0").has("match_all")).isTrue();
        assertThat(query.at("/sort/0/updatedAt/order").asString()).isEqualTo("desc");
        assertThat(query.has("post_filter")).isFalse();
        assertThat(query.get("from").asInt()).isEqualTo(40);
    }

    @Test
    void highlightsBecomeSegmentsOfPlainText() {
        String fragment = "Per " + Texts.MATCH_START + "diem" + Texts.MATCH_END + " is <b>50</b> "
                + Texts.MATCH_START + "EUR" + Texts.MATCH_END;
        assertThat(Texts.segments(fragment)).containsExactly(
                new SearchDtos.Segment("Per ", false),
                new SearchDtos.Segment("diem", true),
                new SearchDtos.Segment(" is <b>50</b> ", false),
                new SearchDtos.Segment("EUR", true));
    }

    @Test
    void extractedTextIsTidied() {
        String raw = "  Title\r\n\r\n\r\n\r\nFirst   line\t with gaps \n\u0000Second line  \n\n";
        assertThat(Texts.clean(raw)).isEqualTo("Title\n\nFirst line with gaps\nSecond line");
        assertThat(Texts.clean("cut in half: \uD83D")).as("half a surrogate pair is dropped").isEqualTo("cut in half:");
        assertThat(Texts.withoutMarkers("A fake title")).isEqualTo("A fake title");
    }

    @Test
    void retryPausesDoubleUpToTenMinutes() {
        assertThat(SearchQueue.pauseAfter(1)).hasSeconds(5);
        assertThat(SearchQueue.pauseAfter(2)).hasSeconds(10);
        assertThat(SearchQueue.pauseAfter(5)).hasSeconds(80);
        assertThat(SearchQueue.pauseAfter(30)).hasMinutes(10);
    }
}
