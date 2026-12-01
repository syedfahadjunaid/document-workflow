package com.docflow.workflow;

import com.docflow.audit.AuditEntity;
import com.docflow.audit.AuditTrail;
import com.docflow.documents.Document;
import com.docflow.documents.DocumentService;
import com.docflow.shared.Actor;
import com.docflow.shared.DocflowProperties;
import com.docflow.shared.Errors;
import com.docflow.shared.Tenants;
import com.docflow.signatures.SignatureDtos.SignatureView;
import com.docflow.signatures.Signatures;
import com.docflow.workflow.WorkflowDtos.ReviewView;
import com.docflow.workflow.engine.Model;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * A review's signed decisions, and its certificate: a PDF that states which exact file (by SHA-256)
 * was approved or rejected, by whom and when, and whether each signature checks out right now.
 * Generated on request from the signatures (nothing stored), so it can't drift from them.
 *
 * <p>Who may see them: whoever may see the document (VIEW on its folder, or a reviewer of it).
 */
@Service
@Transactional(readOnly = true)
class ReviewCertificates {

    private final WorkflowInstanceRepository instances;
    private final ReviewService reviews;
    private final DocumentService documents;
    private final Signatures signatures;
    private final AuditTrail audit;
    private final Tenants tenants;
    private final DocflowProperties props;
    private final Clock clock;

    ReviewCertificates(WorkflowInstanceRepository instances, ReviewService reviews, DocumentService documents, Signatures signatures,
            AuditTrail audit, Tenants tenants, DocflowProperties props, Clock clock) {
        this.instances = instances;
        this.reviews = reviews;
        this.documents = documents;
        this.signatures = signatures;
        this.audit = audit;
        this.tenants = tenants;
        this.props = props;
        this.clock = clock;
    }

    /** The review's signed decisions, each checked (content, signature, link to the entry before it). */
    List<SignatureView> signaturesOf(Actor actor, long reviewId) {
        WorkflowInstance instance = visibleReview(actor, reviewId);
        return signatures.forReview(actor.tenantId(), instance.getId());
    }

    /** The certificate of a finished review, as a PDF. Issuing one is audited. */
    @Transactional
    byte[] issue(Actor actor, long reviewId) {
        WorkflowInstance instance = visibleReview(actor, reviewId);
        if (instance.getStatus() == Model.ReviewStatus.IN_PROGRESS) {
            throw new Errors.ConflictException("review_in_progress",
                    "This review is still in progress; its certificate is available once it's decided.");
        }
        Document document = documents.reviewedDocument(instance.getDocumentId());
        ReviewView review = reviews.reviewFor(actor, instance, document);
        DocumentService.VersionFile file = documents.versionFile(instance.getVersionId());
        List<SignatureView> signed = signatures.forReview(actor.tenantId(), instance.getId());
        String tenantName = tenants.find(actor.tenantId()).map(Tenants.Tenant::name).orElse(actor.tenantId());
        byte[] pdf = CertificatePdf.render(new CertificatePdf.Data(tenantName, document.getTitle(), review, file, signed,
                signatures.keys(), clock.instant(), actor.username(), props.publicUrl()));
        audit.record(actor, "CERTIFICATE_ISSUED", AuditEntity.REVIEW, instance.getId(), document.getId(),
                Map.of("versionNumber", file.number(), "signatures", signed.size(),
                        "allValid", signed.stream().allMatch(SignatureView::valid)));
        return pdf;
    }

    /** The review, if the caller may see its document; otherwise 404 either way. */
    private WorkflowInstance visibleReview(Actor actor, long reviewId) {
        WorkflowInstance instance = instances.findById(reviewId).orElseThrow(() -> new Errors.NotFoundException("Review", reviewId));
        documents.visible(actor, instance.getDocumentId());
        return instance;
    }
}
