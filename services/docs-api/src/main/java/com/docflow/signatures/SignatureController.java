package com.docflow.signatures;

import com.docflow.signatures.SignatureDtos.ChainReport;
import com.docflow.signatures.SignatureDtos.KeyView;
import com.docflow.shared.Actor;
import java.util.List;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** The server's public keys (for checking signatures elsewhere) and the chain check (admins, auditors). */
@RestController
class SignatureController {

    private final Signatures signatures;

    SignatureController(Signatures signatures) {
        this.signatures = signatures;
    }

    @GetMapping("/api/signatures/keys")
    List<KeyView> keys() {
        return signatures.keys();
    }

    /** Recomputes the caller's tenant's whole chain and reports the first broken link, if any. */
    @GetMapping("/api/signatures/verify")
    @PreAuthorize("hasAnyRole('ADMIN', 'AUDITOR')")
    ChainReport verify(Actor actor) {
        return signatures.verifyChain(actor.tenantId());
    }
}
