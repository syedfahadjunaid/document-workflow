package com.docflow.search;

import com.docflow.documents.DocumentStatus;
import java.util.Collection;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * Builds the OpenSearch query for a search. Pure (no I/O), so the rules are easy to test.
 *
 * <p>The one rule that matters most: <b>the permission filter is part of the query</b> ({@code
 * bool.filter}: the tenant and the folders the caller may see). A document outside those folders
 * never matches, so it can't show up in the results, in a highlighted snippet, in the total or in
 * the per-status counts. Filtering the results afterwards would get all of those wrong (and leak
 * through the counts).
 *
 * <p>The status chosen in the UI, by contrast, goes into {@code post_filter}: it narrows the hits,
 * but the counts per status are computed before it, so every chip keeps showing its number.
 */
final class SearchQuery {

    static final int MAX_QUERY_LENGTH = 200;
    static final int MAX_PAGE_SIZE = 50;
    /** OpenSearch's default limit for from + size; deeper paging needs a different technique. */
    static final int MAX_RESULT_WINDOW = 1000;

    private SearchQuery() {}

    /**
     * @param folderIds the folders the caller may see (at least one)
     * @param text      what the user typed (blank: everything, newest first). Simple query syntax:
     *                  all words must match, "quotes" for a phrase, -word to exclude, prefix*
     * @param status    only documents with this status, or null for all
     */
    static ObjectNode build(String tenantId, Collection<Long> folderIds, String text, DocumentStatus status, int from, int size) {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("from", from);
        body.put("size", size);
        body.put("track_total_hits", true);                         // exact totals, not "10,000+"
        body.putObject("_source").putArray("excludes").add("content"); // the hits don't need the whole text

        ObjectNode bool = body.putObject("query").putObject("bool");
        boolean everything = text.isBlank();
        if (everything) {
            bool.putArray("must").addObject().putObject("match_all");
        } else {
            ObjectNode words = bool.putArray("must").addObject().putObject("simple_query_string");
            words.put("query", text);
            words.putArray("fields").add("title^3").add("fileName^2").add("content");
            words.put("default_operator", "and");
        }
        ArrayNode filter = bool.putArray("filter");
        filter.addObject().putObject("term").put("tenantId", tenantId);
        ArrayNode folders = filter.addObject().putObject("terms").putArray("folderId");
        folderIds.forEach(folders::add);
        bool.putArray("must_not").addObject().putObject("term").put("status", DocumentStatus.ARCHIVED.name());

        if (status != null) {
            body.putObject("post_filter").putObject("term").put("status", status.name());
        }
        body.putObject("aggs").putObject("statuses").putObject("terms").put("field", "status").put("size", 10);

        ObjectNode highlight = body.putObject("highlight");
        highlight.putArray("pre_tags").add(String.valueOf(Texts.MATCH_START));
        highlight.putArray("post_tags").add(String.valueOf(Texts.MATCH_END));
        ObjectNode fields = highlight.putObject("fields");
        fields.putObject("title").put("number_of_fragments", 0);                       // the whole title
        fields.putObject("content").put("fragment_size", 160).put("number_of_fragments", 3);

        ArrayNode sort = body.putArray("sort");
        if (!everything) {
            sort.add("_score");
        }
        sort.addObject().putObject("updatedAt").put("order", "desc");
        sort.addObject().putObject("documentId").put("order", "desc");
        return body;
    }
}
