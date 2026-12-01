package com.docflow.search;

import com.docflow.shared.CurrentTenant;
import com.docflow.shared.DocflowProperties;
import com.docflow.shared.Tenants;
import com.docflow.storage.BlobStorage;
import java.io.IOException;
import java.io.InputStream;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.s3.model.S3Exception;

/**
 * Reads the text out of newly stored files: claim one ({@link BlobTexts#claimNext}), stream it from
 * object storage to Tika, store the text. Per tenant, one file per transaction, and no transaction
 * open while Tika works (that can take a while for a big PDF).
 *
 * <p>Outcomes: DONE (text), EMPTY (no text: an image or a scan), FAILED "unreadable" (Tika can't
 * parse it: broken, encrypted) or "missing_file". If Tika can't be reached, the file is tried again
 * later, with growing pauses, and given up on ("gave_up") after {@code max-attempts}.
 *
 * <p>Only files the virus scanner passed are read (an older file waits for its background scan);
 * a quarantined file's text is dropped by a database trigger: FAILED "quarantined" (V8).
 */
@Component
class TextExtractor {

    private static final Logger log = LoggerFactory.getLogger(TextExtractor.class);
    private static final int MAX_FILES_PER_TENANT_AND_RUN = 20;
    private static final Duration FIRST_RETRY = Duration.ofSeconds(30);

    private final Tenants tenants;
    private final BlobTexts texts;
    private final BlobStorage storage;
    private final Tika tika;
    private final Clock clock;
    private final Duration lease;
    private final int maxAttempts;

    TextExtractor(Tenants tenants, BlobTexts texts, BlobStorage storage, Tika tika, Clock clock, DocflowProperties props) {
        this.tenants = tenants;
        this.texts = texts;
        this.storage = storage;
        this.tika = tika;
        this.clock = clock;
        this.lease = props.search().lease();
        this.maxAttempts = props.search().maxAttempts();
    }

    @Scheduled(fixedDelayString = "${docflow.search.extraction-interval}")
    void scheduled() {
        int extracted = extractPending();
        if (extracted > 0) {
            log.debug("Read the text of {} file(s)", extracted);
        }
    }

    /** Extracts every file that is due, for every tenant. @return how many files were handled */
    int extractPending() {
        int total = 0;
        for (Tenants.Tenant tenant : tenants.all()) {
            total += CurrentTenant.callAs(tenant.id(), () -> extractTenant(tenant.id()));
        }
        return total;
    }

    private int extractTenant(String tenant) {
        int handled = 0;
        for (int i = 0; i < MAX_FILES_PER_TENANT_AND_RUN; i++) {
            Instant now = clock.instant();
            Optional<BlobTexts.Claim> claim = texts.claimNext(tenant, now, now.plus(lease));
            if (claim.isEmpty()) {
                break;
            }
            if (!extract(tenant, claim.get())) {
                break; // Tika is unavailable: the rest waits for the next run
            }
            handled++;
        }
        return handled;
    }

    /** @return false if Tika (or the store) is unavailable and the file must wait */
    boolean extract(String tenant, BlobTexts.Claim claim) {
        Tika.Result result;
        try (InputStream content = storage.read(BlobStorage.blobKey(tenant, claim.sha256()))) {
            result = tika.extract(content, claim.sizeBytes());
        } catch (S3Exception e) {
            if (e.statusCode() == 404) {
                log.error("File {} of tenant {} is missing from object storage", claim.sha256(), tenant);
                texts.finish(tenant, claim.sha256(), TextStatus.FAILED, null, false, "missing_file", clock.instant());
                return true;
            }
            return tryAgainLater(tenant, claim, e);
        } catch (Tika.TikaUnavailableException | SdkException | IOException e) {
            return tryAgainLater(tenant, claim, e);
        }
        Instant now = clock.instant();
        switch (result) {
            case Tika.Extracted extracted when extracted.text().isEmpty() ->
                    texts.finish(tenant, claim.sha256(), TextStatus.EMPTY, null, false, null, now);
            case Tika.Extracted extracted ->
                    texts.finish(tenant, claim.sha256(), TextStatus.DONE, extracted.text(), extracted.truncated(), null, now);
            case Tika.Unreadable unreadable -> {
                log.info("Tika can't read file {} of tenant {} (HTTP {})", claim.sha256(), tenant, unreadable.status());
                texts.finish(tenant, claim.sha256(), TextStatus.FAILED, null, false, "unreadable", now);
            }
        }
        return true;
    }

    private boolean tryAgainLater(String tenant, BlobTexts.Claim claim, Exception cause) {
        int attempt = claim.attempts() + 1;
        Instant now = clock.instant();
        if (attempt >= maxAttempts) {
            log.error("Giving up on the text of file {} of tenant {} after {} attempts", claim.sha256(), tenant, attempt, cause);
            texts.finish(tenant, claim.sha256(), TextStatus.FAILED, null, false, "gave_up", now);
            return true;
        }
        Duration pause = FIRST_RETRY.multipliedBy(1L << Math.min(attempt - 1, 10));
        log.warn("Text extraction of file {} failed (attempt {}), retrying in {}: {}", claim.sha256(), attempt, pause, cause.toString());
        texts.retryLater(tenant, claim.sha256(), now.plus(pause));
        return false;
    }
}
