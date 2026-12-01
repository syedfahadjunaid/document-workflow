package com.docflow.audit;

import com.docflow.shared.Actor;
import java.util.List;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** The tenant's whole audit trail, for auditors and administrators. */
@RestController
class AuditController {

    private final AuditTrail trail;

    AuditController(AuditTrail trail) {
        this.trail = trail;
    }

    @GetMapping("/api/audit")
    @PreAuthorize("hasAnyRole('AUDITOR', 'ADMIN')")
    List<AuditTrail.Event> recent(Actor actor, @RequestParam(required = false) Long beforeId,
            @RequestParam(defaultValue = "50") int limit) {
        return trail.recent(actor, beforeId, limit);
    }
}
