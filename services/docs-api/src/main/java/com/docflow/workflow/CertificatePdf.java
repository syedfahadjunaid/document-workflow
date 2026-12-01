package com.docflow.workflow;

import com.docflow.documents.DocumentService;
import com.docflow.signatures.SignatureDtos.KeyView;
import com.docflow.signatures.SignatureDtos.SignatureView;
import com.docflow.workflow.WorkflowDtos.ReviewStepView;
import com.docflow.workflow.WorkflowDtos.ReviewView;
import java.awt.Color;
import java.io.ByteArrayOutputStream;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import org.openpdf.text.Chunk;
import org.openpdf.text.Document;
import org.openpdf.text.Element;
import org.openpdf.text.Font;
import org.openpdf.text.FontFactory;
import org.openpdf.text.PageSize;
import org.openpdf.text.Paragraph;
import org.openpdf.text.Phrase;
import org.openpdf.text.Rectangle;
import org.openpdf.text.pdf.PdfPCell;
import org.openpdf.text.pdf.PdfPTable;
import org.openpdf.text.pdf.PdfWriter;

/**
 * Draws the certificate PDF (OpenPDF). Pure: data in, bytes out.
 *
 * <p>Uses the PDF standard fonts (Helvetica, Courier), which every reader has but which only cover
 * Western European characters: text in other scripts would need an embedded font.
 */
final class CertificatePdf {

    /**
     * Everything on the certificate.
     *
     * @param keys the server's public keys (the one that signed is named, with where to fetch it)
     */
    record Data(String tenantName, String documentTitle, ReviewView review, DocumentService.VersionFile file,
            List<SignatureView> signatures, List<KeyView> keys, Instant issuedAt, String issuedTo, String publicUrl) {}

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss 'UTC'").withZone(ZoneOffset.UTC);
    private static final Font TITLE = FontFactory.getFont(FontFactory.HELVETICA_BOLD, 20);
    private static final Font HEADING = FontFactory.getFont(FontFactory.HELVETICA_BOLD, 12);
    private static final Font LABEL = FontFactory.getFont(FontFactory.HELVETICA_BOLD, 9);
    private static final Font TEXT = FontFactory.getFont(FontFactory.HELVETICA, 9);
    private static final Font SMALL = FontFactory.getFont(FontFactory.HELVETICA, 7.5f);
    private static final Font MONO = FontFactory.getFont(FontFactory.COURIER, 7.5f);
    private static final Font OK = FontFactory.getFont(FontFactory.HELVETICA_BOLD, 9, new Color(0x04, 0x78, 0x57));
    private static final Font BAD = FontFactory.getFont(FontFactory.HELVETICA_BOLD, 9, new Color(0xB9, 0x1C, 0x1C));

    private CertificatePdf() {}

    static byte[] render(Data data) {
        ReviewView review = data.review();
        boolean approved = review.status() == com.docflow.workflow.engine.Model.ReviewStatus.APPROVED;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Document pdf = new Document(PageSize.A4, 48, 48, 48, 48);
        PdfWriter.getInstance(pdf, out);
        pdf.addTitle((approved ? "Approval certificate: " : "Review record: ") + data.documentTitle());
        pdf.addCreator("DocFlow");
        pdf.addAuthor(data.tenantName());
        pdf.open();

        pdf.add(new Paragraph(approved ? "Approval certificate" : "Review record", TITLE));
        pdf.add(new Paragraph(data.tenantName() + " · DocFlow · review " + review.id(), TEXT));
        pdf.add(spacer());

        DocumentService.VersionFile file = data.file();
        pdf.add(new Paragraph("Document", HEADING));
        PdfPTable document = facts();
        fact(document, "Title", data.documentTitle());
        fact(document, "Version", "v" + file.number() + " (document " + file.documentId() + ")");
        fact(document, "File", file.fileName() + " · " + file.mimeType() + " · " + file.sizeBytes() + " bytes");
        mono(document, "SHA-256", file.sha256());
        fact(document, "Uploaded", file.createdBy() + ", " + TIME.format(file.createdAt()));
        if (file.deletedAt() != null) {
            fact(document, "File deleted", TIME.format(file.deletedAt()) + " by a retention policy (its hash and signatures remain)");
        }
        pdf.add(document);

        pdf.add(new Paragraph("Review", HEADING));
        PdfPTable process = facts();
        fact(process, "Workflow", review.workflowName() + " (" + review.workflowKey() + ", version " + review.workflowVersion() + ")");
        fact(process, "Submitted", review.submittedBy() + ", " + TIME.format(review.submittedAt())
                + (review.submitComment() == null ? "" : ": \"" + review.submitComment() + "\""));
        fact(process, "Outcome", review.status() + (review.finishedAt() == null ? "" : ", " + TIME.format(review.finishedAt()))
                + (review.decidedBy() == null ? "" : ", by " + review.decidedBy())
                + (review.outcomeComment() == null ? "" : ": \"" + review.outcomeComment() + "\""));
        for (ReviewStepView step : review.steps()) {
            fact(process, "Step " + step.number(), step.name() + " (" + step.mode() + "): " + step.state());
        }
        pdf.add(process);

        pdf.add(new Paragraph("Signed decisions", HEADING));
        PdfPTable decisions = new PdfPTable(new float[] {0.6f, 0.6f, 1.6f, 1.2f, 2.2f, 1.4f});
        decisions.setWidthPercentage(100);
        decisions.setSpacingBefore(4);
        decisions.setSpacingAfter(4);
        for (String header : new String[] {"#", "Step", "Approver", "Decision", "Signed at", "Signature"}) {
            decisions.addCell(cell(new Phrase(header, LABEL), true));
        }
        for (SignatureView signature : data.signatures()) {
            decisions.addCell(cell(new Phrase(String.valueOf(signature.seq()), TEXT), false));
            decisions.addCell(cell(new Phrase(String.valueOf(signature.step()), TEXT), false));
            decisions.addCell(cell(new Phrase(signature.signer(), TEXT), false));
            decisions.addCell(cell(new Phrase(signature.decision(), TEXT), false));
            decisions.addCell(cell(new Phrase(TIME.format(signature.signedAt()), TEXT), false));
            decisions.addCell(cell(new Phrase(signature.valid() ? "valid" : "INVALID", signature.valid() ? OK : BAD), false));
        }
        pdf.add(decisions);
        for (SignatureView signature : data.signatures()) {
            Paragraph detail = new Paragraph();
            detail.add(new Chunk("#" + signature.seq() + "  hash ", SMALL));
            detail.add(new Chunk(signature.hash(), MONO));
            detail.add(new Chunk("  key " + signature.keyId(), SMALL));
            pdf.add(detail);
            if (!signature.valid()) {
                pdf.add(new Paragraph("    " + signature.problem().message(), BAD));
            }
        }
        pdf.add(spacer());

        pdf.add(new Paragraph("Verification", HEADING));
        boolean allValid = !data.signatures().isEmpty() && data.signatures().stream().allMatch(SignatureView::valid);
        pdf.add(new Paragraph(allValid
                ? "All " + data.signatures().size() + " signatures were checked when this certificate was issued: each matches its "
                        + "content, was made with this server's key, and is linked to the signature before it."
                : data.signatures().isEmpty() ? "This review has no signed decisions."
                : "WARNING: at least one signature does not check out (see above). Treat this record as tampered with.",
                allValid ? OK : BAD));
        pdf.add(new Paragraph("Each decision is signed with Ed25519 over a canonical text (\"DocFlow signed decision v1\"), "
                + "which includes the file's SHA-256 and the previous signature's hash. Public keys: "
                + data.publicUrl() + "/api/signatures/keys", SMALL));
        for (KeyView key : data.keys()) {
            pdf.add(new Paragraph(key.keyId() + (key.current() ? " (current)" : "") + ", created " + TIME.format(key.createdAt()), SMALL));
        }
        pdf.add(spacer());
        Paragraph footer = new Paragraph("Issued " + TIME.format(data.issuedAt()) + " to " + data.issuedTo() + ".", SMALL);
        footer.setAlignment(Element.ALIGN_RIGHT);
        pdf.add(footer);
        pdf.close();
        return out.toByteArray();
    }

    private static PdfPTable facts() {
        PdfPTable table = new PdfPTable(new float[] {1, 4});
        table.setWidthPercentage(100);
        table.setSpacingBefore(4);
        table.setSpacingAfter(10);
        return table;
    }

    private static void fact(PdfPTable table, String label, String value) {
        table.addCell(cell(new Phrase(label, LABEL), false));
        table.addCell(cell(new Phrase(value, TEXT), false));
    }

    private static void mono(PdfPTable table, String label, String value) {
        table.addCell(cell(new Phrase(label, LABEL), false));
        table.addCell(cell(new Phrase(value, MONO), false));
    }

    private static PdfPCell cell(Phrase phrase, boolean header) {
        PdfPCell cell = new PdfPCell(phrase);
        cell.setBorder(Rectangle.BOTTOM);
        cell.setBorderColor(new Color(0xE2, 0xE8, 0xF0));
        cell.setPadding(4);
        if (header) {
            cell.setBackgroundColor(new Color(0xF1, 0xF5, 0xF9));
        }
        return cell;
    }

    private static Paragraph spacer() {
        return new Paragraph(" ", TEXT);
    }
}
