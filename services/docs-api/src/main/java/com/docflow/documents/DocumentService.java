package com.docflow.documents;

import com.docflow.audit.AuditEntity;
import com.docflow.audit.AuditTrail;
import com.docflow.documents.DocumentDtos.CurrentVersion;
import com.docflow.documents.DocumentDtos.DocumentDetail;
import com.docflow.documents.DocumentDtos.DocumentSummary;
import com.docflow.documents.DocumentDtos.VersionView;
import com.docflow.documents.scanning.ScanStatus;
import com.docflow.documents.scanning.VirusScans;
import com.docflow.folders.FolderAccess;
import com.docflow.folders.Permission;
import com.docflow.shared.Actor;
import com.docflow.shared.DocflowProperties;
import com.docflow.shared.Errors;
import com.docflow.storage.BlobStorage;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Reading documents, renaming, archiving and restoring them, and handing out download links.
 * Uploads (new documents and versions) are in {@link UploadService}; the review workflow changes a
 * document's status through the {@code review*} methods below.
 *
 * <p>Permissions come from the document's folder ({@link FolderAccess}): VIEW to read and
 * download, EDIT to change. A reviewer of the document may read it even without folder permission
 * ({@link ReviewerAccess}). A document the caller can't see answers 404.
 */
@Service
@Transactional(readOnly = true)
public class DocumentService {

    private static final String SUMMARY_SELECT = """
            SELECT d.id, d.folder_id, d.title, d.status, d.owner, d.updated_at, d.updated_by,
                   v.number, v.file_name, v.mime_type, v.size_bytes, v.created_at AS version_created_at
            FROM documents d
            JOIN document_versions v ON v.tenant_id = d.tenant_id AND v.id = d.current_version_id
            """;

    private final DocumentRepository documents;
    private final DocumentVersionRepository versions;
    private final FolderAccess access;
    private final AuditTrail audit;
    private final BlobStorage storage;
    private final JdbcClient jdbc;
    private final DocflowProperties props;
    private final ObjectProvider<ReviewerAccess> reviewers;
    private final VersionPurges purges;
    private final VirusScans scans;
    private final Clock clock;

    /**
     * A version's file, as the review workflow signs and certifies it.
     *
     * @param deletedAt when retention deleted the file (null: it's there)
     */
    public record VersionFile(long documentId, int number, String fileName, String mimeType, long sizeBytes, String sha256,
            String createdBy, Instant createdAt, Instant deletedAt) {}

    DocumentService(DocumentRepository documents, DocumentVersionRepository versions, FolderAccess access, AuditTrail audit,
            BlobStorage storage, JdbcClient jdbc, DocflowProperties props, ObjectProvider<ReviewerAccess> reviewers,
            VersionPurges purges, VirusScans scans, Clock clock) {
        this.documents = documents;
        this.versions = versions;
        this.access = access;
        this.audit = audit;
        this.storage = storage;
        this.jdbc = jdbc;
        this.props = props;
        this.reviewers = reviewers;
        this.purges = purges;
        this.scans = scans;
        this.clock = clock;
    }

    /** The documents in a folder (VIEW), sorted by title; archived ones only when asked. */
    public List<DocumentSummary> inFolder(Actor actor, long folderId, boolean includeArchived) {
        access.require(actor, folderId, Permission.VIEW);
        return jdbc.sql(SUMMARY_SELECT + """
                WHERE d.tenant_id = :tenant AND d.folder_id = :folder AND (:archived OR d.status <> 'ARCHIVED')
                ORDER BY lower(d.title), d.id
                """)
                .param("tenant", actor.tenantId())
                .param("folder", folderId)
                .param("archived", includeArchived)
                .query(DocumentService::summary)
                .list();
    }

    /**
     * Documents whose title contains {@code text} (all documents if blank), most recently changed
     * first, across every folder the caller can see. The permission filter is part of the query
     * (only visible folder ids), never applied to the results afterwards, so the limit and the
     * order are right and nothing invisible is ever loaded.
     */
    public List<DocumentSummary> search(Actor actor, String text, int limit) {
        List<Long> folders = new ArrayList<>(access.visibleFolders(actor).keySet());
        if (folders.isEmpty()) {
            return List.of();
        }
        String query = text == null ? "" : text.strip();
        return jdbc.sql(SUMMARY_SELECT + """
                WHERE d.tenant_id = :tenant AND d.folder_id IN (:folders) AND d.status <> 'ARCHIVED'
                  AND (:text = '' OR d.title ILIKE :pattern ESCAPE '\\')
                ORDER BY d.updated_at DESC, d.id DESC
                LIMIT :limit
                """)
                .param("tenant", actor.tenantId())
                .param("folders", folders)
                .param("text", query)
                .param("pattern", "%" + escapeLike(query) + "%")
                .param("limit", Math.clamp(limit, 1, 100))
                .query(DocumentService::summary)
                .list();
    }

    public DocumentDetail detail(Actor actor, long documentId) {
        Document document = visible(actor, documentId);
        return detail(document, require(actor, document, Permission.VIEW));
    }

    @Transactional
    public DocumentDetail rename(Actor actor, long documentId, DocumentDtos.RenameDocument request) {
        Document document = visible(actor, documentId);
        Permission permission = require(actor, document, Permission.EDIT);
        requireVersion(document, request.version());
        String title = request.title().strip();
        String before = document.getTitle();
        if (!before.equals(title)) {
            document.rename(title, actor, clock.instant());
            documents.flush();
            audit.record(actor, "DOCUMENT_RENAMED", AuditEntity.DOCUMENT, documentId, documentId,
                    Map.of("from", before, "to", title));
        }
        return detail(document, permission);
    }

    /** Archive or restore (EDIT), if the document's status allows it. */
    @Transactional
    public DocumentDetail act(Actor actor, long documentId, String actionName, DocumentDtos.ActionRequest request) {
        DocumentAction action = DocumentAction.fromPath(actionName)
                .orElseThrow(() -> new Errors.NotFoundException("Action", actionName));
        Document document = visible(actor, documentId);
        Permission permission = require(actor, document, Permission.EDIT);
        requireVersion(document, request.version());
        DocumentStatus before = document.getStatus();
        document.apply(action, actor, clock.instant());
        documents.flush();
        audit.record(actor, "DOCUMENT_" + switch (action) {
            case ARCHIVE -> "ARCHIVED";
            case RESTORE -> "RESTORED";
            case ADD_VERSION, RENAME, SUBMIT, PUBLISH, SEND_BACK ->
                    throw new IllegalStateException("not an action endpoint: " + action);
        }, AuditEntity.DOCUMENT, documentId, documentId, Map.of("from", before, "to", document.getStatus()));
        return detail(document, permission);
    }

    /**
     * A short-lived link to download one version (VIEW). The link goes straight to the object
     * store, so the bytes never pass through the API; it names the file and forces a download
     * (attachment), and the download is recorded in the audit trail when the link is issued.
     */
    @Transactional
    public BlobStorage.SignedRequest download(Actor actor, long documentId, int number) {
        visible(actor, documentId);
        DocumentVersion version = versions.findByDocumentIdAndNumber(documentId, number)
                .orElseThrow(() -> new Errors.NotFoundException("Version", number));
        Instant deletedAt = purges.deletedVersions(actor.tenantId(), documentId).get(version.getId());
        if (deletedAt != null) {
            throw new Errors.GoneException("version_deleted", "Version " + number + "'s file was deleted on " + deletedAt
                    + " by a retention policy. Its record, hash and signatures remain.");
        }
        requireNotQuarantined(actor.tenantId(), version.getBlobSha256(), "downloaded");
        audit.record(actor, "VERSION_DOWNLOADED", AuditEntity.DOCUMENT, documentId, documentId,
                Map.of("number", number, "fileName", version.getFileName(), "sha256", version.getBlobSha256()));
        return storage.signDownload(BlobStorage.blobKey(actor.tenantId(), version.getBlobSha256()), version.getFileName(),
                version.getMimeType(), props.uploads().downloadUrlTtl());
    }

    /** Everything that happened to the document, newest first (VIEW). */
    public List<AuditTrail.Event> history(Actor actor, long documentId) {
        visible(actor, documentId);
        return audit.forDocument(actor, documentId, 200);
    }

    /** The document, if it exists and the caller may see it; otherwise 404 either way. */
    public Document visible(Actor actor, long documentId) {
        Document document = documents.findById(documentId).orElseThrow(() -> new Errors.NotFoundException("Document", documentId));
        if (permissionFor(actor, document).isEmpty()) {
            throw new Errors.NotFoundException("Document", documentId);
        }
        return document;
    }

    /**
     * The caller's permission on the document: their folder permission, or VIEW if they review (or
     * reviewed) it. Empty: they may not see it.
     */
    public Optional<Permission> permissionFor(Actor actor, Document document) {
        Optional<Permission> folder = access.permissionOn(actor, document.getFolderId());
        if (folder.isPresent()) {
            return folder;
        }
        ReviewerAccess reviewerAccess = reviewers.getIfAvailable();
        return reviewerAccess != null && reviewerAccess.isReviewer(actor.tenantId(), actor.username(), document.getId())
                ? Optional.of(Permission.VIEW) : Optional.empty();
    }

    /** @throws Errors.ForbiddenException if the caller's permission on a document they can see is too low */
    private Permission require(Actor actor, Document document, Permission needed) {
        Permission permission = permissionFor(actor, document)
                .orElseThrow(() -> new Errors.NotFoundException("Document", document.getId()));
        if (!permission.includes(needed)) {
            throw new Errors.ForbiddenException("missing_permission",
                    "You need " + needed + " permission on this document's folder (you have " + permission + ").");
        }
        return permission;
    }

    // ---- for the review workflow --------------------------------------------------------------------

    /**
     * Locks the document for submitting it to review: the caller needs EDIT, must have seen its
     * current state ({@code expectedVersion}), and the status must allow SUBMIT.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Document lockForSubmission(Actor actor, long documentId, long expectedVersion) {
        Document document = visible(actor, documentId);
        require(actor, document, Permission.EDIT);
        document = documents.findForUpdate(documentId).orElseThrow(() -> new Errors.NotFoundException("Document", documentId));
        requireVersion(document, expectedVersion);
        if (!document.getStatus().allows(DocumentAction.SUBMIT)) {
            throw new Errors.InvalidTransitionException("document", document.getStatus(), "be submitted for review");
        }
        versions.findById(document.getCurrentVersionId())
                .ifPresent(current -> requireNotQuarantined(actor.tenantId(), current.getBlobSha256(), "submitted for review"));
        return document;
    }

    /**
     * The document as the review workflow needs it (owner, title, status). No permission check: the
     * workflow applies its own rules (only assignees decide) and checks visibility where it must.
     */
    public Document reviewedDocument(long documentId) {
        return documents.findById(documentId).orElseThrow(() -> new Errors.NotFoundException("Document", documentId));
    }

    /** Locks the document for a review decision. No permission check: the engine checks who decides. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Document lockForReview(long documentId) {
        return documents.findForUpdate(documentId).orElseThrow(() -> new Errors.NotFoundException("Document", documentId));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void reviewStarted(Document document, Actor actor) {
        document.apply(DocumentAction.SUBMIT, actor, clock.instant());
        documents.flush();
    }

    /** The review approved {@code versionId}: published. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void reviewApproved(Document document, long versionId, Actor actor) {
        document.publish(versionId, actor, clock.instant());
        documents.flush();
    }

    /** The review was rejected or withdrawn: back to a draft. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void reviewEnded(Document document, Actor actor) {
        document.apply(DocumentAction.SEND_BACK, actor, clock.instant());
        documents.flush();
    }

    /** A version's file: what the review workflow signs (its hash) and puts on certificates. No permission check. */
    public VersionFile versionFile(long versionId) {
        DocumentVersion version = versions.findById(versionId).orElseThrow(() -> new Errors.NotFoundException("Version", versionId));
        Instant deletedAt = purges.deletedVersions(version.getTenantId(), version.getDocumentId()).get(versionId);
        return new VersionFile(version.getDocumentId(), version.getNumber(), version.getFileName(), version.getMimeType(),
                version.getSizeBytes(), version.getBlobSha256(), version.getCreatedBy(), version.getCreatedAt(), deletedAt);
    }

    /** The number of a version (as in "v3"), for review views and emails. */
    public int versionNumber(long versionId) {
        return versions.findById(versionId).map(DocumentVersion::getNumber)
                .orElseThrow(() -> new Errors.NotFoundException("Version", versionId));
    }

    public DocumentDetail detail(Document document, Permission permission) {
        List<DocumentVersion> all = versions.findByDocumentIdOrderByNumberDesc(document.getId());
        int current = all.stream().filter(v -> Objects.equals(v.getId(), document.getCurrentVersionId()))
                .mapToInt(DocumentVersion::getNumber).findFirst().orElse(0);
        Integer published = all.stream().filter(v -> Objects.equals(v.getId(), document.getPublishedVersionId()))
                .map(DocumentVersion::getNumber).findFirst().orElse(null);
        Map<Long, Instant> deleted = purges.deletedVersions(document.getTenantId(), document.getId());
        Map<String, VirusScans.Scan> scanned = scans.of(document.getTenantId(),
                all.stream().map(DocumentVersion::getBlobSha256).distinct().toList());
        boolean canEdit = permission.includes(Permission.EDIT);
        List<String> allowed = canEdit
                ? List.of(DocumentAction.RENAME, DocumentAction.ARCHIVE, DocumentAction.RESTORE).stream()
                        .filter(document.getStatus()::allows).map(DocumentAction::pathName).toList()
                : List.of();
        return new DocumentDetail(document.getId(), document.getFolderId(), document.getTitle(), document.getStatus(),
                document.getOwner(), document.getCreatedBy(), document.getCreatedAt(), document.getUpdatedBy(),
                document.getUpdatedAt(), document.getVersion(), permission, allowed,
                canEdit && document.getStatus().allows(DocumentAction.ADD_VERSION), current, published,
                all.stream().map(v -> new VersionView(v.getNumber(), v.getFileName(), v.getMimeType(), v.getSizeBytes(),
                        v.getBlobSha256(), v.getComment(), v.getCreatedBy(), v.getCreatedAt(), v.getNumber() == current,
                        deleted.get(v.getId()), scanView(scanned.get(v.getBlobSha256()))))
                        .toList());
    }

    /** A file ClamAV flagged is quarantined: 409 for anything that would hand it out or approve it. */
    private void requireNotQuarantined(String tenantId, String sha256, String what) {
        scans.of(tenantId, sha256).filter(scan -> scan.status() == ScanStatus.INFECTED).ifPresent(scan -> {
            throw new Errors.ConflictException("file_quarantined", "This file is quarantined: the virus scanner found "
                    + scan.signature() + " in it. It can't be " + what + ".");
        });
    }

    private static DocumentDtos.ScanView scanView(VirusScans.Scan scan) {
        return scan == null ? null : new DocumentDtos.ScanView(scan.status().name(), scan.signature(), scan.scannedAt());
    }

    private static void requireVersion(Document document, long expected) {
        if (document.getVersion() != expected) {
            throw Errors.staleVersion("document");
        }
    }

    private static DocumentSummary summary(ResultSet rs, int row) throws SQLException {
        return new DocumentSummary(rs.getLong("id"), rs.getLong("folder_id"), rs.getString("title"),
                DocumentStatus.valueOf(rs.getString("status")), rs.getString("owner"),
                rs.getObject("updated_at", OffsetDateTime.class).toInstant(), rs.getString("updated_by"),
                new CurrentVersion(rs.getInt("number"), rs.getString("file_name"), rs.getString("mime_type"),
                        rs.getLong("size_bytes"), rs.getObject("version_created_at", OffsetDateTime.class).toInstant()));
    }

    /** Makes %, _ and \ match themselves in an ILIKE pattern. */
    static String escapeLike(String text) {
        return text.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }
}
