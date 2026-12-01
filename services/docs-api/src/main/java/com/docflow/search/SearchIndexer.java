package com.docflow.search;

import com.docflow.documents.DocumentSnapshots;
import com.docflow.documents.DocumentSnapshots.Snapshot;
import com.docflow.search.SearchQueue.Claimed;
import com.docflow.shared.CurrentTenant;
import com.docflow.shared.DocflowProperties;
import com.docflow.shared.Errors;
import com.docflow.shared.Tenants;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Sends queued documents to OpenSearch (see {@link SearchQueue} for the claim / write / finish
 * steps). Per tenant (row-level security: one tenant per transaction), in batches.
 *
 * <p>A document is written with its CURRENT state, read when it's indexed, not the state at the
 * moment of the change: however many changes piled up, one write brings the index up to date. The
 * write waits until the documents are searchable ({@code refresh=wait_for}), so "no longer queued"
 * means "findable".
 */
@Component
class SearchIndexer {

    private static final Logger log = LoggerFactory.getLogger(SearchIndexer.class);
    /** Small batches: each document carries up to max-text-chars characters of text. */
    private static final int BATCH = 25;
    private static final int MAX_BATCHES_PER_TENANT_AND_RUN = 40;

    private final Tenants tenants;
    private final SearchQueue queue;
    private final SearchIndexes indexes;
    private final OpenSearch openSearch;
    private final DocumentSnapshots snapshots;
    private final BlobTexts texts;
    private final Clock clock;
    private final Duration lease;

    SearchIndexer(Tenants tenants, SearchQueue queue, SearchIndexes indexes, OpenSearch openSearch, DocumentSnapshots snapshots,
            BlobTexts texts, Clock clock, DocflowProperties props) {
        this.tenants = tenants;
        this.queue = queue;
        this.indexes = indexes;
        this.openSearch = openSearch;
        this.snapshots = snapshots;
        this.texts = texts;
        this.clock = clock;
        this.lease = props.search().lease();
    }

    @Scheduled(fixedDelayString = "${docflow.search.index-interval}")
    void scheduled() {
        int indexed = indexPending();
        if (indexed > 0) {
            log.debug("Indexed {} document(s)", indexed);
        }
    }

    /** Indexes everything that is due, for every tenant. @return how many documents were written */
    int indexPending() {
        int total = 0;
        for (Tenants.Tenant tenant : tenants.all()) {
            total += CurrentTenant.callAs(tenant.id(), () -> indexTenant(tenant.id()));
        }
        return total;
    }

    private int indexTenant(String tenant) {
        int indexed = 0;
        for (int i = 0; i < MAX_BATCHES_PER_TENANT_AND_RUN; i++) {
            Instant now = clock.instant();
            List<Claimed> claimed = queue.claim(tenant, BATCH, now, now.plus(lease));
            if (claimed.isEmpty()) {
                break;
            }
            int written = index(tenant, claimed, now);
            if (written < 0) {
                break; // OpenSearch is unavailable: the rest waits for the next run
            }
            indexed += written;
        }
        return indexed;
    }

    /** @return how many were written, or -1 if OpenSearch is unavailable */
    private int index(String tenant, List<Claimed> claimed, Instant now) {
        try {
            indexes.ensure(tenant);
            Map<Long, Claimed> byDocument = claimed.stream().collect(Collectors.toMap(Claimed::documentId, Function.identity()));
            List<Snapshot> documents = snapshots.of(tenant, byDocument.keySet());
            Map<String, BlobTexts.Text> documentTexts = texts.of(tenant,
                    documents.stream().map(Snapshot::blobSha256).distinct().toList());
            Map<String, Claimed> byIndexId = new HashMap<>();
            List<OpenSearch.BulkItem> items = new ArrayList<>();
            for (Snapshot document : documents) {
                OpenSearch.BulkItem item = IndexDocuments.of(tenant, document, documentTexts.get(document.blobSha256()));
                items.add(item);
                byIndexId.put(item.id(), byDocument.get(document.documentId()));
            }
            List<Claimed> done = new ArrayList<>(claimed);
            done.removeAll(byIndexId.values()); // documents that no longer exist: nothing to index
            if (!items.isEmpty()) {
                for (OpenSearch.BulkOutcome outcome : openSearch.bulk(OpenSearch.writeAlias(tenant), true, items, false, true)) {
                    Claimed row = byIndexId.get(outcome.id());
                    if (outcome.error() == null) {
                        done.add(row);
                    } else {
                        log.warn("OpenSearch refused document {}: {}", outcome.id(), outcome.error());
                        queue.failed(tenant, List.of(row), outcome.error(), now);
                    }
                }
            }
            queue.indexed(tenant, done);
            return done.size();
        } catch (OpenSearch.IndexMissingException e) {
            // Deleted behind our back: the next batch creates a new index and queues everything for it.
            log.warn("The search index of tenant {} is missing; creating a new one", tenant);
            indexes.forget(tenant);
            queue.release(tenant, claimed);
            return 0;
        } catch (Errors.ServiceUnavailableException e) {
            log.warn("OpenSearch unavailable, {} document(s) wait for a later attempt: {}", claimed.size(), e.getMessage());
            queue.failed(tenant, claimed, e.getMessage(), now);
            return -1;
        } catch (RuntimeException e) {
            // A bug, or OpenSearch refusing our request: keep the documents queued, with growing pauses.
            log.error("Indexing {} document(s) of tenant {} failed", claimed.size(), tenant, e);
            queue.failed(tenant, claimed, String.valueOf(e.getMessage()), now);
            return -1;
        }
    }
}
