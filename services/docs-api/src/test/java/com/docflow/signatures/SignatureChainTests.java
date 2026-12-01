package com.docflow.signatures;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.docflow.IntegrationTest;
import com.docflow.TestUsers;
import java.util.List;
import java.util.concurrent.Callable;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/**
 * Every review decision is signed and chained, and the chain shows tampering: a changed field, a
 * re-hashed entry without a valid signature, a removed entry, a foreign key. The tamper tests edit
 * the database as its superuser with triggers switched off ({@code session_replication_role =
 * replica}: what an attacker with full database access could do), then put everything back.
 */
class SignatureChainTests extends IntegrationTest {

    @Autowired
    private SigningKeys keys;

    @Test
    void everyDecisionIsSignedWithTheExactFileItWasAbout() throws Exception {
        long document = reviewableDocument(TestUsers.FRED, unique("Signed-"));
        String sha256 = get("/api/documents/" + document, TestUsers.FRED).get("versions").get(0).get("sha256").asString();
        long review = approveAll(document);

        JsonNode signatures = get("/api/reviews/" + review + "/signatures", TestUsers.FRED);
        assertThat(signatures.valueStream().map(s -> s.get("signer").asString())).containsExactly("liam", "dora", "victor");
        assertThat(signatures.valueStream().map(s -> s.get("decision").asString())).containsOnly("APPROVED");
        assertThat(signatures.valueStream().map(s -> s.get("step").asInt())).containsExactly(1, 2, 2);
        for (JsonNode signature : signatures) {
            assertThat(signature.get("valid").asBoolean()).isTrue();
            assertThat(signature.get("versionSha256").asString()).isEqualTo(sha256);
            assertThat(signature.get("keyId").asString()).isEqualTo(keys.currentKeyId());
        }
        assertThat(signatures.get(1).get("previousHash").asString()).as("chained").isEqualTo(signatures.get(0).get("hash").asString());
        assertThat(signatures.get(0).get("commentSha256").asString()).as("liam's comment, by hash").hasSize(64);

        JsonNode chain = get("/api/signatures/verify", TestUsers.AUDREY);
        assertThat(chain.get("intact").asBoolean()).isTrue();
        assertThat(chain.get("headSeq").asLong()).isGreaterThanOrEqualTo(signatures.get(2).get("seq").asLong());
    }

    @Test
    void aRejectionIsSignedToo() throws Exception {
        long document = reviewableDocument(TestUsers.FRED, unique("Rejected-"));
        submitReview(TestUsers.FRED, document, "policy-review").andExpect(status().isCreated());
        long review = reviewOf(TestUsers.FRED, document).get("current").get("id").asLong();
        decide(TestUsers.LIAM, taskOn(TestUsers.LIAM, document), "reject", "Not compliant").andExpect(status().isOk());

        JsonNode signatures = get("/api/reviews/" + review + "/signatures", TestUsers.FRED);
        assertThat(signatures).hasSize(1);
        assertThat(signatures.get(0).get("decision").asString()).isEqualTo("REJECTED");
        assertThat(signatures.get(0).get("valid").asBoolean()).isTrue();
    }

    @Test
    void aChangedEntryIsTheFirstBrokenLink() throws Exception {
        long seq = signedEntry();
        tamper("UPDATE signatures SET decision = 'REJECTED' WHERE tenant_id = 'acme' AND seq = " + seq);
        try {
            JsonNode problem = verify().get("firstProblem");
            assertThat(problem.get("seq").asLong()).isEqualTo(seq);
            assertThat(problem.get("kind").asString()).isEqualTo("altered");
        } finally {
            tamper("UPDATE signatures SET decision = 'APPROVED' WHERE tenant_id = 'acme' AND seq = " + seq);
        }
        assertThat(verify().get("intact").asBoolean()).as("restored").isTrue();
    }

    @Test
    void aReHashedEntryStillFailsItsSignature() throws Exception {
        long seq = signedEntry();
        JsonNode original = superuser().sql("SELECT row_to_json(s)::text FROM signatures s WHERE tenant_id = 'acme' AND seq = :seq")
                .param("seq", seq).query(String.class).single().transform(json::readTree);
        SignedEntry forged = new SignedEntry("acme", seq, original.get("document_id").asLong(), original.get("version_number").asInt(),
                original.get("version_sha256").asString(), original.get("review_id").asLong(), original.get("task_id").asLong(),
                original.get("step").asInt(), "REJECTED", original.get("signer").asString(),
                java.time.OffsetDateTime.parse(original.get("signed_at").asString()).toInstant(),
                original.get("comment_sha256").isNull() ? null : original.get("comment_sha256").asString(),
                original.get("previous_hash").asString());
        tamper("UPDATE signatures SET decision = 'REJECTED', hash = '" + forged.hash() + "' WHERE tenant_id = 'acme' AND seq = " + seq);
        try {
            JsonNode problem = verify().get("firstProblem");
            assertThat(problem.get("seq").asLong()).isEqualTo(seq);
            assertThat(problem.get("kind").asString()).isEqualTo("bad_signature");
        } finally {
            tamper("UPDATE signatures SET decision = 'APPROVED', hash = '" + original.get("hash").asString()
                    + "' WHERE tenant_id = 'acme' AND seq = " + seq);
        }
        assertThat(verify().get("intact").asBoolean()).isTrue();
    }

    @Test
    void aRemovedEntryLeavesAGap() throws Exception {
        long seq = signedEntry();
        tamper("UPDATE signatures SET seq = seq + 1000000000 WHERE tenant_id = 'acme' AND seq = " + seq); // "gone"
        try {
            JsonNode problem = verify().get("firstProblem");
            assertThat(problem.get("seq").asLong()).isEqualTo(seq);
            assertThat(problem.get("kind").asString()).isEqualTo("missing");
        } finally {
            tamper("UPDATE signatures SET seq = seq - 1000000000 WHERE tenant_id = 'acme' AND seq = " + (seq + 1_000_000_000L));
        }
        assertThat(verify().get("intact").asBoolean()).isTrue();
    }

    @Test
    void aKeyThatIsNotInTheKeystoreIsNotTrusted() throws Exception {
        long seq = signedEntry();
        String keyId = superuser().sql("SELECT key_id FROM signatures WHERE tenant_id = 'acme' AND seq = :seq")
                .param("seq", seq).query(String.class).single();
        tamper("UPDATE signatures SET key_id = 'ed25519-0000000000000000' WHERE tenant_id = 'acme' AND seq = " + seq);
        try {
            assertThat(verify().get("firstProblem").get("kind").asString()).isEqualTo("unknown_key");
        } finally {
            tamper("UPDATE signatures SET key_id = '" + keyId + "' WHERE tenant_id = 'acme' AND seq = " + seq);
        }
    }

    @Test
    void theDatabaseItselfRefusesChangesAndEntriesThatDontContinueTheChain() throws Exception {
        long seq = signedEntry();
        assertThatThrownBy(() -> superuser().sql("UPDATE signatures SET decision = 'REJECTED' WHERE tenant_id = 'acme' AND seq = :seq")
                .param("seq", seq).update()).hasMessageContaining("append-only");
        assertThatThrownBy(() -> asApp("acme", jdbc -> jdbc.sql("DELETE FROM signatures WHERE seq = :seq").param("seq", seq).update()))
                .hasStackTraceContaining("permission denied");
        assertThatThrownBy(() -> superuser().sql("""
                INSERT INTO signatures (tenant_id, seq, document_id, version_number, version_sha256, review_id, task_id, step,
                                        decision, signer, signed_at, previous_hash, hash, key_id, signature)
                SELECT tenant_id, seq + 1000, document_id, version_number, version_sha256, review_id, task_id + 0, step,
                       decision, signer, signed_at, previous_hash, hash, key_id, signature
                FROM signatures WHERE tenant_id = 'acme' AND seq = :seq
                """).param("seq", seq).update()).hasMessageContaining("does not continue the chain");
    }

    @Test
    void simultaneousDecisionsAreChainedOneAfterTheOther() throws Exception {
        long document = reviewableDocument(TestUsers.FRED, unique("Race-"));
        submitReview(TestUsers.FRED, document, "policy-review").andExpect(status().isCreated());
        decide(TestUsers.LIAM, taskOn(TestUsers.LIAM, document), "approve", null).andExpect(status().isOk());
        long dora = taskOn(TestUsers.DORA, document);
        long victor = taskOn(TestUsers.VICTOR, document);
        List<Callable<Integer>> both = List.of(
                () -> decide(TestUsers.DORA, dora, "approve", null).andReturn().getResponse().getStatus(),
                () -> decide(TestUsers.VICTOR, victor, "approve", null).andReturn().getResponse().getStatus());
        assertThat(race(both)).containsExactly(200, 200);

        long review = reviewOf(TestUsers.FRED, document).get("past").get(0).get("id").asLong();
        JsonNode signatures = get("/api/reviews/" + review + "/signatures", TestUsers.FRED);
        assertThat(signatures).hasSize(3);
        assertThat(signatures.get(2).get("seq").asLong()).isEqualTo(signatures.get(1).get("seq").asLong() + 1);
        assertThat(verify().get("intact").asBoolean()).isTrue();
    }

    @Test
    void theChainIsForAdminsAndAuditorsAndTheKeysAreForEveryone() throws Exception {
        performGet("/api/signatures/verify", TestUsers.FRED).andExpect(status().isForbidden());
        get("/api/signatures/verify", TestUsers.ALICE);
        JsonNode published = get("/api/signatures/keys", TestUsers.FRED);
        assertThat(published.get(0).get("keyId").asString()).isEqualTo(keys.currentKeyId());
        assertThat(published.get(0).get("publicKeyPem").asString()).startsWith("-----BEGIN PUBLIC KEY-----");
        assertThat(published.get(0).get("current").asBoolean()).isTrue();
        // Globex has its own chain: Acme's entries aren't in it.
        JsonNode globex = get("/api/signatures/verify", TestUsers.GARY);
        assertThat(globex.get("intact").asBoolean()).isTrue();
    }

    // ---- helpers -------------------------------------------------------------------------------------

    /** Runs policy-review to the end: liam (legal), then dora and victor (directors). @return the review id */
    private long approveAll(long document) throws Exception {
        submitReview(TestUsers.FRED, document, "policy-review").andExpect(status().isCreated());
        long review = reviewOf(TestUsers.FRED, document).get("current").get("id").asLong();
        decide(TestUsers.LIAM, taskOn(TestUsers.LIAM, document), "approve", "Fine by legal").andExpect(status().isOk());
        decide(TestUsers.DORA, taskOn(TestUsers.DORA, document), "approve", null).andExpect(status().isOk());
        decide(TestUsers.VICTOR, taskOn(TestUsers.VICTOR, document), "approve", null).andExpect(status().isOk());
        return review;
    }

    /** A fresh approval's entry number. */
    private long signedEntry() throws Exception {
        long document = reviewableDocument(TestUsers.FRED, unique("Tamper-"));
        submitReview(TestUsers.FRED, document, "policy-review").andExpect(status().isCreated());
        long review = reviewOf(TestUsers.FRED, document).get("current").get("id").asLong();
        decide(TestUsers.LIAM, taskOn(TestUsers.LIAM, document), "approve", null).andExpect(status().isOk());
        return get("/api/reviews/" + review + "/signatures", TestUsers.FRED).get(0).get("seq").asLong();
    }

    private JsonNode verify() throws Exception {
        return get("/api/signatures/verify", TestUsers.AUDREY);
    }

    /** Runs SQL as the superuser with triggers off, in one transaction (a DO block). */
    private void tamper(String sql) {
        superuser().sql("DO $$ BEGIN PERFORM set_config('session_replication_role', 'replica', true); " + sql + "; END $$").update();
    }
}
