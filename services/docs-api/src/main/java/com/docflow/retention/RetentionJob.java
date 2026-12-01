package com.docflow.retention;

import com.docflow.retention.RetentionDtos.RunResult;
import com.docflow.shared.CurrentTenant;
import com.docflow.shared.Tenants;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Runs retention for every tenant, every {@code docflow.retention.interval}. */
@Component
class RetentionJob {

    private static final Logger log = LoggerFactory.getLogger(RetentionJob.class);

    private final Tenants tenants;
    private final RetentionRun run;

    RetentionJob(Tenants tenants, RetentionRun run) {
        this.tenants = tenants;
        this.run = run;
    }

    @Scheduled(fixedDelayString = "${docflow.retention.interval}", initialDelayString = "PT1M")
    void scheduled() {
        for (Tenants.Tenant tenant : tenants.all()) {
            try {
                RunResult result = CurrentTenant.callAs(tenant.id(), () -> run.run(tenant.id()));
                if (result.versionsDeleted() > 0 || result.filesRemoved() > 0) {
                    log.info("Retention in tenant {}: {} replaced version(s) deleted, {} file(s) removed from storage",
                            tenant.id(), result.versionsDeleted(), result.filesRemoved());
                }
            } catch (RuntimeException e) {
                log.error("Retention failed in tenant {}; the next run tries again", tenant.id(), e);
            }
        }
    }
}
