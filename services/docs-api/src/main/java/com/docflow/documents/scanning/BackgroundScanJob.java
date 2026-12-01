package com.docflow.documents.scanning;

import com.docflow.shared.Actor;
import com.docflow.shared.CurrentTenant;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import software.amazon.awssdk.core.exception.SdkException;

/**
 * Scans the files stored before scanning existed (status PENDING), one at a time, per tenant: claim
 * one (a short transaction), stream it from object storage to ClamAV (no transaction open), record
 * the verdict. If ClamAV can't be reached, the file is tried again later; the rest wait for the
 * next run. New uploads never come here: they're scanned before they're accepted.
 */
@Component
public class BackgroundScanJob {

    private static final Logger log = LoggerFactory.getLogger(BackgroundScanJob.class);
    private static final int MAX_FILES_PER_TENANT_AND_RUN = 50;
    private static final Duration LEASE = Duration.ofMinutes(10);
    private static final Duration RETRY = Duration.ofMinutes(1);

    private final Tenants tenants;
    private final VirusScans scans;
    private final ClamAv clamAv;
    private final BlobStorage storage;
    private final TransactionTemplate tx;
    private final Clock clock;

    BackgroundScanJob(Tenants tenants, VirusScans scans, ClamAv clamAv, BlobStorage storage,
            PlatformTransactionManager transactions, Clock clock) {
        this.tenants = tenants;
        this.scans = scans;
        this.clamAv = clamAv;
        this.storage = storage;
        this.tx = new TransactionTemplate(transactions);
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${docflow.scanning.background-interval}")
    void scheduled() {
        int scanned = scanPending();
        if (scanned > 0) {
            log.info("Scanned {} file(s) stored before scanning existed", scanned);
        }
    }

    /** Scans every PENDING file that is due, for every tenant. @return how many were judged */
    public int scanPending() {
        int total = 0;
        for (Tenants.Tenant tenant : tenants.all()) {
            total += CurrentTenant.callAs(tenant.id(), () -> scanTenant(tenant.id()));
        }
        return total;
    }

    private int scanTenant(String tenant) {
        int scanned = 0;
        for (int i = 0; i < MAX_FILES_PER_TENANT_AND_RUN; i++) {
            Instant now = clock.instant();
            Optional<String> sha256 = scans.claimNextPending(tenant, now, now.plus(LEASE));
            if (sha256.isEmpty()) {
                break;
            }
            ClamAv.Verdict verdict;
            try (InputStream content = storage.read(BlobStorage.blobKey(tenant, sha256.get()))) {
                verdict = clamAv.scan(content);
            } catch (ClamAv.ScannerUnavailableException | ClamAv.NotScannableException | SdkException | IOException e) {
                log.warn("Background scan of file {} in tenant {} postponed: {}", sha256.get(), tenant, e.getMessage());
                scans.retryLater(tenant, sha256.get(), clock.instant().plus(RETRY));
                break;
            }
            Instant at = clock.instant();
            switch (verdict) {
                case ClamAv.Clean clean -> tx.executeWithoutResult(status -> scans.recordClean(tenant, sha256.get(), clean.engine(), at));
                case ClamAv.Infected infected -> {
                    log.warn("ClamAV found {} in stored file {} of tenant {}: quarantined", infected.signature(), sha256.get(), tenant);
                    tx.executeWithoutResult(status -> scans.recordInfected(Actor.system(tenant), sha256.get(), infected.signature(),
                            infected.engine(), at));
                }
            }
            scanned++;
        }
        return scanned;
    }
}
