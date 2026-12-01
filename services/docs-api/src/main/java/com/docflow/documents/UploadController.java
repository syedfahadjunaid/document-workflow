package com.docflow.documents;

import com.docflow.shared.Actor;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Uploads in two calls around a direct PUT to object storage: start (get a signed URL), PUT the
 * bytes there, complete (the API verifies and records the version). See {@link UploadService}.
 */
@RestController
class UploadController {

    private final UploadService service;

    UploadController(UploadService service) {
        this.service = service;
    }

    @PostMapping("/api/uploads")
    @ResponseStatus(HttpStatus.CREATED)
    DocumentDtos.StartedUpload start(@Valid @RequestBody DocumentDtos.StartUpload request, Actor actor) {
        return service.start(actor, request);
    }

    @PostMapping("/api/uploads/{id}/complete")
    DocumentDtos.DocumentDetail complete(@PathVariable UUID id, Actor actor) {
        return service.complete(actor, id);
    }
}
