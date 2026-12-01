package com.docflow.search;

import com.docflow.audit.AuditEntity;
import com.docflow.audit.AuditTrail;
import com.docflow.documents.DocumentSnapshots;
import com.docflow.documents.DocumentSnapshots.Snapshot;
import com.docflow.search.OpenSearch.Alias;
import com.docflow.search.OpenSearch.AliasMove;
import com.docflow.search.SearchDtos.RebuildResult;
import com.docflow.shared.Actor;
import com.docflow.shared.CurrentTenant;
import com.docflow.shared.Errors;
import com.docflow.shared.Tenants;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Each tenant's index: creating it when there is none, and rebuilding it from Postgres.
 *
 * <p><b>Rebuild</b> (an admin's command; e.g. after a mapping change, or if the index is suspect):
 * <ol>
 *   <li>create a new, empty index;</li>
 *   <li>point the <em>write</em> alias at it: from now on the indexer writes there;</li>
 *   <li>copy every document from Postgres into it with "create only", so nothing the indexer
 *       wrote meanwhile (which is newer) is overwritten;</li>
 *   <li>point the <em>read</em> alias at it: searches switch over in one atomic step;</li>
 *   <li>delete the old index.</li>
 * </ol>
 * Searches keep answering from the old index until the new one is complete. If anything fails
 * on the way, the aliases go back and the half-built index is deleted.
 */
@Service
class SearchIndexes {

    private static final Logger log = LoggerFactory.getLogger(SearchIndexes.class);
    private static final int PAGE = 25;
    /** First key of the advisory lock that keeps a tenant's rebuilds one at a time ("SRCH"). */
    private static final int REBUILD_LOCK = 0x53524348;

    private final OpenSearch openSearch;
    private final SearchQueue queue;
    private final BlobTexts texts;
    private final DocumentSnapshots snapshots;
    private final AuditTrail audit;
    private final Tenants tenants;
    private final JdbcClient jdbc;
    private final Clock clock;
    /** Tenants whose index is known to exist (so the indexer doesn't ask OpenSearch every time). */
    private final Set<String> ready = ConcurrentHashMap.newKeySet();

    SearchIndexes(OpenSearch openSearch, SearchQueue queue, BlobTexts texts, DocumentSnapshots snapshots, AuditTrail audit,
            Tenants tenants, JdbcClient jdbc, Clock clock) {
        this.openSearch = openSearch;
        this.queue = queue;
        this.texts = texts;
        this.snapshots = snapshots;
        this.audit = audit;
        this.tenants = tenants;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /** At startup, in the background: every tenant gets its index (if OpenSearch is down, the indexer retries). */
    @Async
    @EventListener(ApplicationReadyEvent.class)
    void atStartup() {
        for (Tenants.Tenant tenant : tenants.all()) {
            try {
                CurrentTenant.runAs(tenant.id(), () -> ensure(tenant.id()));
            } catch (RuntimeException e) {
                log.warn("Search index for tenant {} not checked yet: {}", tenant.id(), e.getMessage());
            }
        }
    }

    /**
     * Makes sure the tenant has an index with both aliases. If not (first start, or OpenSearch lost
     * its data), creates one and queues every document of the tenant for it. Call with the
     * tenant bound ({@link CurrentTenant}).
     */
    void ensure(String tenantId) {
        if (ready.contains(tenantId)) {
            return;
        }
        synchronized (this) {
            if (ready.contains(tenantId)) {
                return;
            }
            if (openSearch.indexBehind(OpenSearch.readAlias(tenantId)).isEmpty()) {
                String index = OpenSearch.newIndexName(tenantId, clock.instant());
                openSearch.createIndex(index, List.of(new Alias(OpenSearch.readAlias(tenantId), false),
                        new Alias(OpenSearch.writeAlias(tenantId), true)));
                int queued = queue.enqueueAll(tenantId);
                log.info("Created search index {}; {} document(s) queued for it", index, queued);
            }
            ready.add(tenantId);
        }
    }

    /** The index is gone (deleted behind our back): check again next time. */
    void forget(String tenantId) {
        ready.remove(tenantId);
    }

    /** Rebuilds the caller's tenant's index from Postgres (ADMIN). One rebuild per tenant at a time. */
    @Transactional
    RebuildResult rebuild(Actor actor) {
        String tenant = actor.tenantId();
        boolean locked = jdbc.sql("SELECT pg_try_advisory_xact_lock(:key, hashtext(:tenant))")
                .param("key", REBUILD_LOCK).param("tenant", tenant).query(Boolean.class).single();
        if (!locked) {
            throw new Errors.ConflictException("rebuild_running", "The search index is being rebuilt already. Try again when it's done.");
        }
        long started = System.nanoTime();
        String readAlias = OpenSearch.readAlias(tenant);
        String writeAlias = OpenSearch.writeAlias(tenant);
        Optional<String> previous = openSearch.indexBehind(readAlias);
        Optional<String> previousWriter = openSearch.indexBehind(writeAlias);
        String index = OpenSearch.newIndexName(tenant, clock.instant());
        if (previous.isEmpty()) {
            // Nothing to keep answering from: searches may watch the new index fill up.
            openSearch.createIndex(index, List.of(new Alias(readAlias, false), new Alias(writeAlias, true)));
        } else {
            openSearch.createIndex(index, List.of());
            openSearch.moveAliases(List.of(new AliasMove(writeAlias, previousWriter.orElse(null), index, true)));
        }
        long documents;
        try {
            documents = copyAll(tenant, index);
            openSearch.refresh(index);
            if (previous.isPresent()) {
                openSearch.moveAliases(List.of(new AliasMove(readAlias, previous.get(), index, false)));
            }
        } catch (RuntimeException e) {
            undo(tenant, index, previousWriter);
            throw e;
        }
        previous.filter(old -> !old.equals(index)).ifPresent(openSearch::deleteIndex);
        ready.add(tenant);
        long tookMillis = (System.nanoTime() - started) / 1_000_000;
        audit.record(actor, "SEARCH_INDEX_REBUILT", AuditEntity.SEARCH_INDEX, index, null, Map.of(
                "previousIndex", previous.orElse(""), "documents", documents, "tookMillis", tookMillis));
        log.info("Rebuilt search index {} ({} documents, {} ms), replacing {}", index, documents, tookMillis, previous.orElse("nothing"));
        return new RebuildResult(index, previous.orElse(null), documents, tookMillis);
    }

    /** Copies every document of the tenant into {@code index}, a page at a time. */
    private long copyAll(String tenant, String index) {
        long copied = 0;
        long afterId = 0;
        while (true) {
            List<Snapshot> page = snapshots.page(tenant, afterId, PAGE);
            if (page.isEmpty()) {
                return copied;
            }
            Map<String, BlobTexts.Text> pageTexts = texts.of(tenant, page.stream().map(Snapshot::blobSha256).distinct().toList());
            List<OpenSearch.BulkItem> items = new ArrayList<>();
            for (Snapshot document : page) {
                items.add(IndexDocuments.of(tenant, document, pageTexts.get(document.blobSha256())));
            }
            for (OpenSearch.BulkOutcome outcome : openSearch.bulk(index, false, items, true, false)) {
                if (outcome.error() != null) {
                    throw new IllegalStateException("Couldn't copy " + outcome.id() + " into " + index + ": " + outcome.error());
                }
            }
            copied += page.size();
            afterId = page.getLast().documentId();
        }
    }

    /** Back to how it was: the write alias on the old index again, the new index gone. */
    private void undo(String tenant, String index, Optional<String> previousWriter) {
        try {
            previousWriter.ifPresent(old -> openSearch.moveAliases(
                    List.of(new AliasMove(OpenSearch.writeAlias(tenant), index, old, true))));
            openSearch.deleteIndex(index);
        } catch (RuntimeException e) {
            log.error("Couldn't undo the failed rebuild of {}; the indexer recreates what's missing", index, e);
        }
        ready.remove(tenant);
    }
}
