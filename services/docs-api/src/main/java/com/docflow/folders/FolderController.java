package com.docflow.folders;

import com.docflow.shared.Actor;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * The folder tree and access lists. No {@code @PreAuthorize} here: what a user may do depends on
 * the folder, so {@link FolderService} checks it per call through {@link FolderAccess}.
 */
@RestController
class FolderController {

    private final FolderService service;

    FolderController(FolderService service) {
        this.service = service;
    }

    @GetMapping("/api/folders")
    FolderDtos.FolderTree tree(Actor actor) {
        return service.tree(actor);
    }

    @GetMapping("/api/folders/{id}")
    FolderDtos.FolderView folder(@PathVariable long id, Actor actor) {
        return service.folder(actor, id);
    }

    @PostMapping("/api/folders")
    @ResponseStatus(HttpStatus.CREATED)
    FolderDtos.FolderView create(@Valid @RequestBody FolderDtos.CreateFolder request, Actor actor) {
        return service.create(actor, request);
    }

    @PutMapping("/api/folders/{id}")
    FolderDtos.FolderView rename(@PathVariable long id, @Valid @RequestBody FolderDtos.RenameFolder request, Actor actor) {
        return service.rename(actor, id, request);
    }

    @GetMapping("/api/folders/{id}/acl")
    FolderDtos.AclView acl(@PathVariable long id, Actor actor) {
        return service.acl(actor, id);
    }

    @PutMapping("/api/folders/{id}/acl")
    FolderDtos.AclView replaceAcl(@PathVariable long id, @Valid @RequestBody FolderDtos.AclUpdate update, Actor actor) {
        return service.replaceAcl(actor, id, update);
    }
}
