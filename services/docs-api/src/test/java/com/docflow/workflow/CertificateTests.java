package com.docflow.workflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.docflow.IntegrationTest;
import com.docflow.TestUsers;
import org.junit.jupiter.api.Test;
import org.openpdf.text.pdf.PdfReader;
import org.openpdf.text.pdf.parser.PdfTextExtractor;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;

/** The approval certificate: a PDF naming the exact file, every signed decision, and whether each checks out. */
class CertificateTests extends IntegrationTest {

    @Test
    void anApprovedReviewHasACertificateWithEverySignedDecision() throws Exception {
        String title = unique("Certified-");
        long document = reviewableDocument(TestUsers.FRED, title);
        String sha256 = get("/api/documents/" + document, TestUsers.FRED).get("versions").get(0).get("sha256").asString();
        long review = approve(document);

        MvcResult result = performGet("/api/reviews/" + review + "/certificate", TestUsers.FRED)
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type", MediaType.APPLICATION_PDF_VALUE))
                .andExpect(header().string("Content-Disposition", "attachment; filename=\"review-" + review + "-certificate.pdf\""))
                .andReturn();
        byte[] pdf = result.getResponse().getContentAsByteArray();
        assertThat(new String(pdf, 0, 5, java.nio.charset.StandardCharsets.US_ASCII)).isEqualTo("%PDF-");

        String text = text(pdf);
        assertThat(text).contains("Approval certificate", title, sha256, "liam", "dora", "victor", "APPROVED", "Policy review")
                .contains("All 3 signatures were checked").doesNotContain("INVALID");

        JsonNode audit = get("/api/documents/" + document + "/history", TestUsers.FRED);
        assertThat(audit.get(0).get("action").asString()).isEqualTo("CERTIFICATE_ISSUED");
    }

    @Test
    void aRejectedReviewGetsAReviewRecord() throws Exception {
        long document = reviewableDocument(TestUsers.FRED, unique("Turned-down-"));
        submitReview(TestUsers.FRED, document, "policy-review").andExpect(status().isCreated());
        long review = reviewOf(TestUsers.FRED, document).get("current").get("id").asLong();
        decide(TestUsers.LIAM, taskOn(TestUsers.LIAM, document), "reject", "Missing appendix").andExpect(status().isOk());

        String text = text(performGet("/api/reviews/" + review + "/certificate", TestUsers.FRED)
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray());
        assertThat(text).contains("Review record", "REJECTED", "Missing appendix").doesNotContain("Approval certificate");
    }

    @Test
    void onlyDecidedReviewsAndOnlyForThoseWhoMaySeeTheDocument() throws Exception {
        long document = reviewableDocument(TestUsers.FRED, unique("Pending-"));
        submitReview(TestUsers.FRED, document, "policy-review").andExpect(status().isCreated());
        long review = reviewOf(TestUsers.FRED, document).get("current").get("id").asLong();

        performGet("/api/reviews/" + review + "/certificate", TestUsers.FRED)
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("review_in_progress"));
        performGet("/api/reviews/" + review + "/certificate", TestUsers.NORA).andExpect(status().isNotFound());
        performGet("/api/reviews/" + review + "/signatures", TestUsers.GARY).andExpect(status().isNotFound());
        // A reviewer sees the review's signatures even without folder permission.
        get("/api/reviews/" + review + "/signatures", TestUsers.LIAM);
    }

    private long approve(long document) throws Exception {
        submitReview(TestUsers.FRED, document, "policy-review").andExpect(status().isCreated());
        long review = reviewOf(TestUsers.FRED, document).get("current").get("id").asLong();
        decide(TestUsers.LIAM, taskOn(TestUsers.LIAM, document), "approve", "Fine by legal").andExpect(status().isOk());
        decide(TestUsers.DORA, taskOn(TestUsers.DORA, document), "approve", null).andExpect(status().isOk());
        decide(TestUsers.VICTOR, taskOn(TestUsers.VICTOR, document), "approve", null).andExpect(status().isOk());
        return review;
    }

    private static String text(byte[] pdf) throws Exception {
        PdfReader reader = new PdfReader(pdf);
        StringBuilder text = new StringBuilder();
        PdfTextExtractor extractor = new PdfTextExtractor(reader);
        for (int page = 1; page <= reader.getNumberOfPages(); page++) {
            text.append(extractor.getTextFromPage(page)).append('\n');
        }
        return text.toString();
    }
}
