package com.docflow.search;

import com.docflow.shared.DocflowProperties;
import com.docflow.shared.Errors;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * DocFlow's calls to OpenSearch, over its REST API with Spring's RestClient. No OpenSearch client
 * library: the handful of requests are plain JSON, and this keeps them visible.
 *
 * <p>Per tenant there is one index behind two aliases:
 * <pre>
 * docflow-docs-{tenant}.{timestamp}   the index itself (a rebuild creates a new one)
 * docflow-docs-{tenant}               alias the searches read
 * docflow-docs-{tenant}.write         alias the indexer writes to
 * </pre>
 * Two aliases let a rebuild fill a new index while searches still read the old one. Tenant ids
 * can't contain a dot, so one tenant's names never collide with another's. One index per tenant
 * is also a second wall between tenants: a search only ever names its own tenant's alias.
 *
 * <p>It signs in as "docflow" (basic auth), whose role covers indices named docflow-docs-* and
 * nothing else. OpenSearch being down, slow or refusing the credentials becomes
 * {@link Errors.ServiceUnavailableException} (503 for a search, a later retry for the workers); a
 * missing index or alias becomes {@link IndexMissingException}.
 */
@Component
class OpenSearch {

    static final String PREFIX = "docflow-docs-";
    private static final DateTimeFormatter INDEX_SUFFIX = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS").withZone(ZoneOffset.UTC);
    /** With the charset spelled out: without one, Spring would encode the body as ISO-8859-1 ("é" breaks). */
    private static final MediaType NDJSON = new MediaType("application", "x-ndjson", StandardCharsets.UTF_8);

    /** An index or alias that was asked for doesn't exist. */
    static class IndexMissingException extends RuntimeException {
        IndexMissingException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** One document to write: its id in the index and its JSON. */
    record BulkItem(String id, String json) {}

    /**
     * What became of one bulk item.
     *
     * @param alreadyThere a "create only" item that existed already (the indexer was quicker)
     * @param error        why OpenSearch refused it; null if it was written
     */
    record BulkOutcome(String id, boolean alreadyThere, String error) {

        boolean written() {
            return error == null && !alreadyThere;
        }
    }

    /** An alias on an index; {@code writeIndex} for the alias the indexer writes through. */
    record Alias(String name, boolean writeIndex) {}

    /** Moves {@code alias} from index {@code from} (null: it isn't anywhere yet) to index {@code to}. */
    record AliasMove(String alias, String from, String to, boolean writeIndex) {}

    private final RestClient http;
    private final JsonMapper json;
    private final ObjectNode indexDefinition;

    @Autowired
    OpenSearch(ObjectProvider<RestClient.Builder> builders, DocflowProperties props, JsonMapper json) {
        this(builders.getIfAvailable(RestClient::builder), props.search(), json);
    }

    OpenSearch(RestClient.Builder builder, DocflowProperties.Search search, JsonMapper json) {
        JdkClientHttpRequestFactory requests = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build());
        requests.setReadTimeout(search.requestTimeout());
        this.http = builder.baseUrl(search.opensearchUri().toString())
                .requestFactory(requests)
                .defaultHeaders(headers -> headers.setBasicAuth(search.username(), search.password()))
                .build();
        this.json = json;
        try (InputStream in = new ClassPathResource("search/document-index.json").getInputStream()) {
            this.indexDefinition = (ObjectNode) json.readTree(in);
        } catch (IOException e) {
            throw new UncheckedIOException("search/document-index.json is missing", e);
        }
    }

    static String readAlias(String tenantId) {
        return PREFIX + tenantId;
    }

    static String writeAlias(String tenantId) {
        return PREFIX + tenantId + ".write";
    }

    static String newIndexName(String tenantId, Instant now) {
        return PREFIX + tenantId + "." + INDEX_SUFFIX.format(now);
    }

    /** The index an alias points at, if the alias exists. */
    Optional<String> indexBehind(String alias) {
        try {
            JsonNode body = call("reading alias " + alias, () -> http.get().uri("/{alias}/_alias", alias).retrieve().body(JsonNode.class));
            // {"<index>": {"aliases": {"<alias>": {...}, ...}}}
            for (Map.Entry<String, JsonNode> index : body.properties()) {
                if (index.getValue().path("aliases").has(alias)) {
                    return Optional.of(index.getKey());
                }
            }
            return Optional.empty();
        } catch (IndexMissingException e) {
            return Optional.empty();
        }
    }

    /** Creates an empty index with DocFlow's settings and mappings, and (in the same step) these aliases. */
    void createIndex(String index, List<Alias> aliases) {
        ObjectNode body = indexDefinition.deepCopy();
        ObjectNode aliasesNode = body.putObject("aliases");
        for (Alias alias : aliases) {
            ObjectNode options = aliasesNode.putObject(alias.name());
            if (alias.writeIndex()) {
                options.put("is_write_index", true);
            }
        }
        call("creating index " + index, () -> http.put().uri("/{index}", index)
                .contentType(MediaType.APPLICATION_JSON).body(body).retrieve().toBodilessEntity());
    }

    /** Moves aliases from one index to another, all in one atomic step: no moment without them. */
    void moveAliases(List<AliasMove> moves) {
        ObjectNode body = json.createObjectNode();
        ArrayNode actions = body.putArray("actions");
        for (AliasMove move : moves) {
            if (move.from() != null) {
                actions.addObject().putObject("remove").put("index", move.from()).put("alias", move.alias());
            }
            ObjectNode add = actions.addObject().putObject("add").put("index", move.to()).put("alias", move.alias());
            if (move.writeIndex()) {
                add.put("is_write_index", true);
            }
        }
        call("moving aliases", () -> http.post().uri("/_aliases").contentType(MediaType.APPLICATION_JSON)
                .body(body).retrieve().toBodilessEntity());
    }

    /** Deletes an index; one that doesn't exist is fine. */
    void deleteIndex(String index) {
        try {
            call("deleting index " + index, () -> http.delete().uri("/{index}", index).retrieve().toBodilessEntity());
        } catch (IndexMissingException e) {
            // gone already
        }
    }

    /** Makes everything written to the index so far searchable. */
    void refresh(String index) {
        call("refreshing " + index, () -> http.post().uri("/{index}/_refresh", index).retrieve().toBodilessEntity());
    }

    /** How many documents the index (or alias) holds. */
    long count(String indexOrAlias) {
        JsonNode body = call("counting " + indexOrAlias, () -> http.get().uri("/{index}/_count", indexOrAlias)
                .retrieve().body(JsonNode.class));
        return body.path("count").asLong();
    }

    JsonNode search(String alias, JsonNode query) {
        return call("searching " + alias, () -> http.post().uri("/{alias}/_search", alias)
                .contentType(MediaType.APPLICATION_JSON).body(query).retrieve().body(JsonNode.class));
    }

    /**
     * Writes documents in one request (the _bulk API: one action line and one document line each).
     *
     * @param target          an alias (then OpenSearch must find it as an alias: {@code require_alias}) or an index
     * @param createOnly      add only documents that aren't there yet (a rebuild must not overwrite what the
     *                        indexer wrote meanwhile, which is newer); otherwise add or replace
     * @param waitUntilSearchable return only once the documents are visible to searches
     * @throws IndexMissingException if the target doesn't exist
     */
    List<BulkOutcome> bulk(String target, boolean targetIsAlias, List<BulkItem> items, boolean createOnly,
            boolean waitUntilSearchable) {
        String action = createOnly ? "create" : "index";
        StringBuilder body = new StringBuilder();
        for (BulkItem item : items) {
            ObjectNode meta = json.createObjectNode();
            meta.putObject(action).put("_id", item.id());
            body.append(meta).append('\n').append(item.json()).append('\n');
        }
        JsonNode response = call("writing to " + target, () -> http.post()
                .uri("/{target}/_bulk?require_alias={alias}&refresh={refresh}", target, targetIsAlias,
                        waitUntilSearchable ? "wait_for" : "false")
                .contentType(NDJSON).body(body.toString()).retrieve().body(JsonNode.class));
        List<BulkOutcome> outcomes = new ArrayList<>();
        for (JsonNode entry : response.path("items")) {
            JsonNode result = entry.path(action);
            String id = result.path("_id").asString();
            int status = result.path("status").asInt();
            JsonNode error = result.path("error");
            if ("index_not_found_exception".equals(error.path("type").asString())) {
                throw new IndexMissingException(target + " doesn't exist", null);
            }
            if (status < 300) {
                outcomes.add(new BulkOutcome(id, false, null));
            } else if (createOnly && status == HttpStatus.CONFLICT.value()) {
                outcomes.add(new BulkOutcome(id, true, null));
            } else {
                outcomes.add(new BulkOutcome(id, false, error.path("type").asString() + ": " + error.path("reason").asString()));
            }
        }
        return outcomes;
    }

    /**
     * Runs one request, translating failures. 404: the index or alias is missing. 401/403: OpenSearch
     * refuses our credentials (a configuration problem, but to the caller just "unavailable"). Other
     * 4xx: we sent something wrong, a bug. Everything else (5xx, timeouts, connection refused):
     * unavailable, try again later.
     */
    private <T> T call(String what, Supplier<T> request) {
        try {
            return request.get();
        } catch (HttpClientErrorException.NotFound e) {
            throw new IndexMissingException(what + ": not found", e);
        } catch (HttpClientErrorException.Unauthorized | HttpClientErrorException.Forbidden e) {
            throw new Errors.ServiceUnavailableException("Search isn't available right now (the index refused DocFlow's sign-in).", e);
        } catch (HttpClientErrorException e) {
            throw new IllegalStateException("OpenSearch refused " + what + ": " + e.getResponseBodyAsString(), e);
        } catch (RestClientException e) {
            throw new Errors.ServiceUnavailableException("Search isn't available right now. Try again shortly.", e);
        }
    }
}
