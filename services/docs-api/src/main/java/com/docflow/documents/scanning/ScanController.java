package com.docflow.documents.scanning;

import com.docflow.shared.Actor;
import java.util.List;
import java.util.Map;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Virus scanning at a glance, for admins and auditors: files per status, and what is quarantined. */
@RestController
class ScanController {

    /** @param files stored files per status (PENDING: stored before scanning, not scanned yet) */
    record ScanSummary(Map<ScanStatus, Long> files, List<VirusScans.Quarantined> quarantined) {}

    private final VirusScans scans;

    ScanController(VirusScans scans) {
        this.scans = scans;
    }

    @GetMapping("/api/scans")
    @PreAuthorize("hasAnyRole('ADMIN', 'AUDITOR')")
    ScanSummary summary(Actor actor) {
        return new ScanSummary(scans.counts(actor.tenantId()), scans.quarantined(actor.tenantId()));
    }
}
