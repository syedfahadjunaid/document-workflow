package com.docflow.directory;

import com.docflow.shared.Actor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** The people, groups and roles a workflow step can name: for the workflow designer (admins). */
@RestController
class DirectoryController {

    private final UserDirectory directory;

    DirectoryController(UserDirectory directory) {
        this.directory = directory;
    }

    @GetMapping("/api/directory")
    @PreAuthorize("hasRole('ADMIN')")
    UserDirectory.Overview overview(Actor actor) {
        return directory.overview(actor.tenantId());
    }
}
