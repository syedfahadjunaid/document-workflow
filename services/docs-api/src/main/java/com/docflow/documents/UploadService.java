package com.docflow.documents;

import com.docflow.audit.AuditEntity;
import com.docflow.audit.AuditTrail;
import com.docflow.documents.DocumentDtos.DocumentDetail;
import com.docflow.documents.DocumentDtos.StartUpload;
import com.docflow.documents.DocumentDtos.StartedUpload;
import com.docflow.documents.scanning.ClamAv;
import com.docflow.documents.scanning.ScanStatus;
import com.docflow.documents.scanning.VirusScans;
import com.docflow.folders.FolderAccess;
import com.docflow.folders.Permission;
import com.docflow.shared.Actor;
import com.docflow.shared.DocflowProperties;
import com.docflow.shared.Errors;
import com.docflow.storage.BlobStorage;
import java.io.IOException;
import java.io.InputStream;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import software.amazon.awssdk.core.exception.SdkException;

/**
 * Uploads: how a file becomes a new document or a new version, without its bytes ever passing
 * through the API.
 *
 * <ol>
 *   <li><b>Start</b> ({@code POST /api/uploads}): the client describes the file (name, type, size,
 *       SHA-256). The API checks the caller's EDIT permission, the size and type limits, and the
 *       document's status, then records a PENDING upload and returns a presigned PUT URL for a
 *       staging key. The declared SHA-256 is signed into that URL, so the store refuses any other
 *       bytes. If the tenant already stores identical content, there is nothing to upload.</li>
 *   <li><b>PUT</b>: the browser sends the bytes straight to the object store (via nginx).</li>
 *   <li><b>Complete</b> ({@code POST /api/uploads/{id}/complete}), in three short transactions with
 *       the slow storage work between them, so no database lock is held while a file is read:
 *     <ol type="a">
 *       <li>claim: PENDING to VERIFYING (a second, concurrent "complete" gets 409);</li>
 *       <li>verify, outside any transaction: the staged object's size and its SHA-256, recomputed
 *           by reading it back. A mismatch rejects the upload (422) and deletes the staged file.
 *           Then ClamAV scans it: a virus rejects the upload (422 {@code virus_found}); if ClamAV
 *           can't be reached, the upload goes back to PENDING and the answer is 503 (fail closed:
 *           nothing unscanned becomes a version). Then a server-side copy to
 *           {@code {tenant}/blobs/{sha256}} (skipped if it exists). Content already stored is
 *           accepted only if its scan is clean (a file stored before scanning existed is scanned now);</li>
 *       <li>accept: lock the document, re-check permission, status and "based on the latest
 *           version", insert the version with the next number, point the document at it, and audit
 *           it. If that fails (say, someone uploaded a newer version meanwhile: 409), the upload is
 *           marked REJECTED in its own transaction, so the failure is recorded too.</li>
 *     </ol>
 *   </li>
 * </ol>
 *
 * <p>Completing is idempotent: calling it again for a COMPLETED upload returns the document.
 */
@Service
public class UploadService {

    private static final Logger log = LoggerFactory.getLogger(UploadService.class);

    private final UploadRepository uploads;
    private final DocumentRepository documents;
    private final DocumentVersionRepository versions;
    private final DocumentService documentService;
    private final Blobs blobs;
    private final BlobStorage storage;
    private final FolderAccess access;
    private final AuditTrail audit;
    private final ClamAv clamAv;
    private final VirusScans scans;
    private final DocflowProperties.Uploads limits;
    private final TransactionTemplate tx;
    private final Clock clock;

    UploadService(UploadRepository uploads, DocumentRepository documents, DocumentVersionRepository versions,
            DocumentService documentService, Blobs blobs, BlobStorage storage, FolderAccess access, AuditTrail audit,
            ClamAv clamAv, VirusScans scans, DocflowProperties props, PlatformTransactionManager transactionManager, Clock clock) {
        this.uploads = uploads;
        this.documents = documents;
        this.versions = versions;
        this.documentService = documentService;
        this.blobs = blobs;
        this.storage = storage;
        this.access = access;
        this.audit = audit;
        this.clamAv = clamAv;
        this.scans = scans;
        this.limits = props.uploads();
        this.tx = new TransactionTemplate(transactionManager);
        this.clock = clock;
    }

    // ---- start ----------------------------------------------------------------------------------

    public StartedUpload start(Actor actor, StartUpload request) {
        Upload.DeclaredFile file = declaredFile(request);
        return tx.execute(status -> {
            Instant now = clock.instant();
            UUID id = UUID.randomUUID();
            Optional<Blobs.Stored> stored = blobs.find(actor.tenantId(), file.sha256());
            if (stored.isPresent() && stored.get().sizeBytes() != file.sizeBytes()) {
                throw Errors.BusinessRuleException.forField("size_mismatch", "sizeBytes",
                        "A file with this SHA-256 is stored with a different size; the declared size is wrong.");
            }
            // Content whose bytes retention deleted counts as not stored: it must be uploaded again.
            boolean alreadyStored = stored.isPresent() && !stored.get().deleted();
            String stagingKey = alreadyStored ? null : BlobStorage.stagingKey(actor.tenantId(), id);
            Instant expiresAt = now.plus(limits.urlTtl());

            Upload upload;
            if (request.documentId() != null) {
                if (request.folderId() != null || request.title() != null) {
                    throw Errors.BusinessRuleException.forField("invalid_target", "documentId",
                            "Give either documentId + basedOnVersion (a new version) or folderId + title (a new document).");
                }
                if (request.basedOnVersion() == null) {
                    throw Errors.BusinessRuleException.forField("missing_field", "basedOnVersion",
                            "A new version must say which version it is based on.");
                }
                Document document = documentService.visible(actor, request.documentId());
                access.require(actor, document.getFolderId(), Permission.EDIT);
                if (!document.getStatus().allows(DocumentAction.ADD_VERSION)) {
                    throw new Errors.InvalidTransitionException("document", document.getStatus(), "add version");
                }
                requireLatest(document, request.basedOnVersion()); // fail early; checked again on completion
                upload = Upload.forNewVersion(id, document, request.basedOnVersion(), file, stagingKey, actor, now, expiresAt);
            } else {
                if (request.folderId() == null) {
                    throw Errors.BusinessRuleException.forField("missing_field", "folderId",
                            "Give folderId + title for a new document, or documentId + basedOnVersion for a new version.");
                }
                String title = request.title() == null ? "" : request.title().strip();
                if (title.isEmpty()) {
                    throw Errors.BusinessRuleException.forField("missing_field", "title", "A new document needs a title.");
                }
                access.require(actor, request.folderId(), Permission.EDIT);
                upload = Upload.forNewDocument(id, request.folderId(), title, file, stagingKey, actor, now, expiresAt);
            }
            uploads.save(upload);

            if (stagingKey == null) {
                return new StartedUpload(id, true, null, Map.of(), expiresAt);
            }
            BlobStorage.SignedRequest put = storage.signUpload(stagingKey, file.sha256(), limits.urlTtl());
            return new StartedUpload(id, false, put.url(), put.headers(), expiresAt);
        });
    }

    /** Checks and normalises what the client says about the file (422 with the field on failure). */
    private Upload.DeclaredFile declaredFile(StartUpload request) {
        String fileName = baseName(request.fileName());
        if (fileName.isEmpty() || fileName.length() > 255 || fileName.chars().anyMatch(Character::isISOControl)) {
            throw Errors.BusinessRuleException.forField("invalid_file_name", "fileName",
                    "The file name must be 1 to 255 characters, without control characters.");
        }
        // "text/plain; charset=utf-8" -> "text/plain"
        String mimeType = request.mimeType().split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
        if (!limits.allowedTypes().contains(mimeType)) {
            throw Errors.BusinessRuleException.forField("unsupported_type", "mimeType",
                    "Files of type " + mimeType + " can't be uploaded. Allowed: PDF, Office documents, text, CSV, PNG, JPEG.");
        }
        if (request.sizeBytes() > limits.maxBytes()) {
            throw Errors.BusinessRuleException.forField("too_large", "sizeBytes",
                    "The file is larger than the limit of " + limits.maxBytes() / (1024 * 1024) + " MiB.");
        }
        String comment = request.comment() == null || request.comment().isBlank() ? null : request.comment().strip();
        return new Upload.DeclaredFile(fileName, mimeType, request.sizeBytes(), request.sha256().toLowerCase(Locale.ROOT), comment);
    }

    /** Browsers send a bare name, but some clients send a path: keep only the last part. */
    static String baseName(String fileName) {
        String name = fileName.strip();
        int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        return name.substring(slash + 1).strip();
    }

    // ---- complete -------------------------------------------------------------------------------

    /** What step 1 found: go ahead and verify, already done, or just expired. */
    private sealed interface Claim {
        record Verify(UUID id, String tenantId, String stagingKey, long sizeBytes, String sha256) implements Claim {}

        record AlreadyCompleted(long documentId) implements Claim {}

        record Expired() implements Claim {}
    }

    public DocumentDetail complete(Actor actor, UUID uploadId) {
        // Step 1: claim the upload (a short transaction that commits before any storage work).
        Claim claim = tx.execute(status -> claim(actor, uploadId));
        if (claim instanceof Claim.AlreadyCompleted(long documentId)) {
            return documentService.detail(actor, documentId); // an idempotent retry
        }
        if (!(claim instanceof Claim.Verify verify)) {
            throw expiredError(); // committed as EXPIRED by the claim
        }

        // Step 2: check the bytes that arrived. No transaction is open here.
        String scannedBy; // the ClamAV engine that judged the bytes now (null: judged clean before)
        if (verify.stagingKey() != null) {
            OptionalLong size = storage.size(verify.stagingKey());
            if (size.isEmpty()) {
                tx.executeWithoutResult(status -> release(uploadId));
                throw new Errors.ConflictException("file_not_uploaded",
                        "The file hasn't arrived in storage yet. Upload it to the URL you were given, then complete again.");
            }
            if (size.getAsLong() != verify.sizeBytes()) {
                throw reject(actor, uploadId, verify, new Errors.BusinessRuleException("size_mismatch",
                        "The uploaded file has " + size.getAsLong() + " bytes, not the " + verify.sizeBytes() + " declared."),
                        Map.of("declaredSize", verify.sizeBytes(), "actualSize", size.getAsLong()));
            }
            String actual = storage.sha256Hex(verify.stagingKey());
            if (!actual.equals(verify.sha256())) {
                throw reject(actor, uploadId, verify, new Errors.BusinessRuleException("checksum_mismatch",
                        "The uploaded file's SHA-256 doesn't match the one declared; it was discarded."),
                        Map.of("declaredSha256", verify.sha256(), "actualSha256", actual));
            }
            ClamAv.Verdict verdict = scan(actor, uploadId, verify, verify.stagingKey());
            if (verdict instanceof ClamAv.Infected infected) {
                throw reject(actor, uploadId, verify, virusFound(infected.signature()),
                        Map.of("signature", infected.signature(), "engine", infected.engine()));
            }
            scannedBy = verdict.engine();
            String blobKey = BlobStorage.blobKey(verify.tenantId(), verify.sha256());
            if (!storage.exists(blobKey)) {
                storage.copy(verify.stagingKey(), blobKey);
            }
        } else {
            scannedBy = checkStoredScan(actor, uploadId, verify);
        }

        // Step 3: record the version.
        long documentId;
        try {
            documentId = tx.execute(status -> accept(actor, uploadId, scannedBy));
        } catch (Errors.ConflictException | Errors.NotFoundException | Errors.ForbiddenException e) {
            throw reject(actor, uploadId, verify, e, Map.of("reason", e.getMessage()));
        }
        deleteStagedFile(verify.stagingKey());
        return documentService.detail(actor, documentId);
    }

    private Claim claim(Actor actor, UUID uploadId) {
        Upload upload = uploads.findForUpdate(uploadId)
                // Only the person who started an upload may complete it; to anyone else it doesn't exist.
                .filter(u -> u.getCreatedBy().equals(actor.username()))
                .orElseThrow(() -> new Errors.NotFoundException("Upload", uploadId));
        Instant now = clock.instant();
        return switch (upload.getStatus()) {
            case COMPLETED -> new Claim.AlreadyCompleted(versions.findByUploadId(uploadId)
                    .orElseThrow(() -> new IllegalStateException("Completed upload " + uploadId + " has no version"))
                    .getDocumentId());
            case REJECTED -> throw new Errors.ConflictException("upload_rejected",
                    "This upload was rejected (" + upload.getFailureCode() + "). Start a new upload.");
            case EXPIRED -> throw expiredError();
            case VERIFYING -> throw new Errors.ConflictException("upload_in_progress",
                    "This upload is being verified right now.");
            case PENDING -> {
                if (now.isAfter(upload.getExpiresAt())) {
                    upload.moveTo(UploadStatus.EXPIRED, now, null);
                    audit.record(actor, "UPLOAD_EXPIRED", AuditEntity.UPLOAD, uploadId, upload.getDocumentId(), Map.of());
                    yield new Claim.Expired(); // committed; the caller then answers 409
                }
                upload.moveTo(UploadStatus.VERIFYING, now, null);
                yield new Claim.Verify(uploadId, actor.tenantId(), upload.getStagingKey(), upload.getSizeBytes(), upload.getSha256());
            }
        };
    }

    /**
     * Scans the bytes at {@code key}. ClamAV unavailable: the upload goes back to PENDING and the
     * caller gets 503 (it can complete again later); a file ClamAV can't judge is rejected.
     */
    private ClamAv.Verdict scan(Actor actor, UUID uploadId, Claim.Verify verify, String key) {
        try (InputStream content = storage.read(key)) {
            return clamAv.scan(content);
        } catch (ClamAv.ScannerUnavailableException | SdkException | IOException e) {
            tx.executeWithoutResult(status -> release(uploadId));
            throw new Errors.ServiceUnavailableException("Virus scanning isn't available right now, so nothing was accepted. "
                    + "Complete the upload again in a minute.", e);
        } catch (ClamAv.NotScannableException e) {
            throw reject(actor, uploadId, verify, new Errors.BusinessRuleException("not_scannable",
                    "The virus scanner can't check this file (" + e.getMessage() + "), so it can't be accepted."),
                    Map.of("reason", e.getMessage()));
        }
    }

    /**
     * Content already stored (nothing was uploaded): accepted only if its scan is clean. A file stored
     * before scanning existed is scanned now. @return the engine if it was scanned now, else null
     */
    private String checkStoredScan(Actor actor, UUID uploadId, Claim.Verify verify) {
        Optional<VirusScans.Scan> known = tx.execute(status -> scans.of(verify.tenantId(), verify.sha256()));
        ScanStatus status = known.map(VirusScans.Scan::status).orElse(ScanStatus.PENDING);
        if (status == ScanStatus.CLEAN) {
            return null;
        }
        if (status == ScanStatus.INFECTED) {
            throw reject(actor, uploadId, verify, virusFound(known.get().signature()), Map.of("signature", known.get().signature()));
        }
        ClamAv.Verdict verdict = scan(actor, uploadId, verify, BlobStorage.blobKey(verify.tenantId(), verify.sha256()));
        if (verdict instanceof ClamAv.Infected infected) {
            tx.executeWithoutResult(s -> scans.recordInfected(actor, verify.sha256(), infected.signature(), infected.engine(),
                    clock.instant()));
            throw reject(actor, uploadId, verify, virusFound(infected.signature()), Map.of("signature", infected.signature()));
        }
        return verdict.engine();
    }

    private static Errors.BusinessRuleException virusFound(String signature) {
        return new Errors.BusinessRuleException("virus_found",
                "The virus scanner found " + signature + " in this file. It was not stored.");
    }

    private long accept(Actor actor, UUID uploadId, String scannedBy) {
        Upload upload = uploads.findForUpdate(uploadId).orElseThrow(() -> new Errors.NotFoundException("Upload", uploadId));
        if (upload.getStatus() != UploadStatus.VERIFYING) {
            throw expiredError(); // the cleanup job expired it while we were verifying
        }
        Instant now = clock.instant();
        // Lock the content against retention deleting it at this moment (see VersionPurges).
        blobs.lock(actor.tenantId(), upload.getSha256());
        blobs.record(actor.tenantId(), upload.getSha256(), upload.getSizeBytes(), now);
        if (scannedBy != null) {
            scans.recordClean(actor.tenantId(), upload.getSha256(), scannedBy, now);
        }
        if (blobs.isDeleted(actor.tenantId(), upload.getSha256())) {
            if (upload.getStagingKey() == null) {
                // "Already stored" when this upload started, deleted by retention since: nothing to restore from.
                throw new Errors.ConflictException("file_deleted",
                        "The stored copy of this file was deleted by a retention policy a moment ago. Upload it again.");
            }
            blobs.restore(actor.tenantId(), upload.getSha256());
            String blobKey = BlobStorage.blobKey(actor.tenantId(), upload.getSha256());
            if (!storage.exists(blobKey)) {
                storage.copy(upload.getStagingKey(), blobKey); // retention removed the old bytes after step 2 copied them
            }
        }

        Document document;
        int number;
        if (upload.isNewDocument()) {
            access.require(actor, upload.getFolderId(), Permission.EDIT);
            document = documents.saveAndFlush(Document.create(upload.getFolderId(), upload.getTitle(), actor, now));
            number = 1;
        } else {
            // Lock the document: concurrent uploads for it queue here, one at a time.
            document = documents.findForUpdate(upload.getDocumentId())
                    .orElseThrow(() -> new Errors.NotFoundException("Document", upload.getDocumentId()));
            access.require(actor, document.getFolderId(), Permission.EDIT);
            if (!document.getStatus().allows(DocumentAction.ADD_VERSION)) {
                throw new Errors.InvalidTransitionException("document", document.getStatus(), "add version");
            }
            number = requireLatest(document, upload.getBasedOnVersion()) + 1;
        }

        DocumentVersion version = versions.saveAndFlush(DocumentVersion.of(document.getId(), number, upload, actor, now));
        document.addVersion(version.getId(), actor, now);
        upload.moveTo(UploadStatus.COMPLETED, now, null);

        if (upload.isNewDocument()) {
            audit.record(actor, "DOCUMENT_CREATED", AuditEntity.DOCUMENT, document.getId(), document.getId(),
                    Map.of("title", document.getTitle(), "folderId", document.getFolderId()));
        }
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("number", number);
        details.put("fileName", upload.getFileName());
        details.put("mimeType", upload.getMimeType());
        details.put("sizeBytes", upload.getSizeBytes());
        details.put("sha256", upload.getSha256());
        details.put("deduplicated", upload.getStagingKey() == null);
        details.put("uploadId", uploadId.toString());
        audit.record(actor, "VERSION_ADDED", AuditEntity.DOCUMENT, document.getId(), document.getId(), details);
        return document.getId();
    }

    /** @return the current version number, if it is the one the upload was based on */
    private int requireLatest(Document document, int basedOnVersion) {
        int current = versions.findById(document.getCurrentVersionId())
                .orElseThrow(() -> new IllegalStateException("Document " + document.getId() + " has no current version"))
                .getNumber();
        if (current != basedOnVersion) {
            throw new Errors.ConflictException("stale_version", "Someone uploaded version " + current
                    + " after the version " + basedOnVersion + " you based this on. Look at it first, then upload again.");
        }
        return current;
    }

    /** The file isn't there yet: back to PENDING, so the client can PUT it and complete again. */
    private void release(UUID uploadId) {
        uploads.findForUpdate(uploadId).ifPresent(upload -> {
            if (upload.getStatus() == UploadStatus.VERIFYING) {
                upload.moveTo(UploadStatus.PENDING, clock.instant(), null);
            }
        });
    }

    /**
     * Records the rejection (in its own transaction, so it is kept although the request fails),
     * deletes the staged file, and returns {@code error} for the caller to throw.
     */
    private RuntimeException reject(Actor actor, UUID uploadId, Claim.Verify verify, RuntimeException error,
            Map<String, Object> details) {
        String code = switch (error) {
            case Errors.BusinessRuleException rule -> rule.code();
            case Errors.ConflictException conflict -> conflict.code();
            case Errors.ForbiddenException forbidden -> forbidden.code();
            default -> "not_found";
        };
        Map<String, Object> auditDetails = new LinkedHashMap<>();
        auditDetails.put("code", code);
        auditDetails.putAll(details);
        tx.executeWithoutResult(status -> uploads.findForUpdate(uploadId).ifPresent(upload -> {
            if (upload.getStatus() == UploadStatus.VERIFYING) {
                upload.moveTo(UploadStatus.REJECTED, clock.instant(), code);
                audit.record(actor, "UPLOAD_REJECTED", AuditEntity.UPLOAD, uploadId, upload.getDocumentId(), auditDetails);
            }
        }));
        deleteStagedFile(verify.stagingKey());
        return error;
    }

    private void deleteStagedFile(String stagingKey) {
        if (stagingKey == null) {
            return;
        }
        try {
            storage.delete(stagingKey);
        } catch (RuntimeException e) {
            // Harmless: an orphaned staging object; the bucket's staging/ prefix can be swept.
            log.warn("Could not delete staged file {}: {}", stagingKey, e.getMessage());
        }
    }

    private static Errors.ConflictException expiredError() {
        return new Errors.ConflictException("upload_expired", "This upload expired before it was completed. Start a new upload.");
    }
}
