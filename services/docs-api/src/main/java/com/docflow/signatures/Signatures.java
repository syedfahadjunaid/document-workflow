package com.docflow.signatures;

import com.docflow.signatures.SignatureDtos.ChainReport;
import com.docflow.signatures.SignatureDtos.Decision;
import com.docflow.signatures.SignatureDtos.KeyView;
import com.docflow.signatures.SignatureDtos.Problem;
import com.docflow.signatures.SignatureDtos.SignatureView;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Signs review decisions into a per-tenant hash chain, and checks chains.
 *
 * <p><b>Signing</b> happens in the same transaction as the decision itself (a decision can't be
 * committed unsigned). Appending takes an advisory lock per tenant, so entries are numbered and
 * linked one at a time; a trigger refuses any entry that doesn't continue the chain.
 *
 * <p><b>Checking</b> recomputes everything from the stored fields: each entry's hash, the link to
 * the entry before it, and its Ed25519 signature with the key from the keystore. Changing any
 * field, removing or inserting an entry, or re-signing with another key shows up as the first
 * broken link. (It can't tell what the original said: only that it was changed, and where.)
 */
@Service
@Transactional(readOnly = true)
public class Signatures {

    /** First key of the advisory lock that makes appends to a tenant's chain one at a time ("SIGN"). */
    private static final int CHAIN_LOCK = 0x5349474E;
    private static final int PAGE = 500;
    private static final String COLUMNS = """
            seq, document_id, version_number, version_sha256, review_id, task_id, step, decision, signer, signed_at,
            comment_sha256, previous_hash, hash, key_id, signature""";

    /** An entry as stored: its fields, plus the hash, key and signature it was stored with. */
    private record Stored(SignedEntry entry, String hash, String keyId, String signature) {}

    private final JdbcClient jdbc;
    private final SigningKeys keys;
    private final Clock clock;

    Signatures(JdbcClient jdbc, SigningKeys keys, Clock clock) {
        this.jdbc = jdbc;
        this.keys = keys;
        this.clock = clock;
    }

    /** Signs a decision: the next entry of the tenant's chain. Call inside the decision's transaction. */
    @Transactional(propagation = Propagation.MANDATORY)
    public SignatureView sign(Decision decision) {
        String tenant = decision.tenantId();
        jdbc.sql("SELECT pg_advisory_xact_lock(:key, hashtext(:tenant))")
                .param("key", CHAIN_LOCK).param("tenant", tenant)
                .query((RowCallbackHandler) rs -> { });
        Optional<Stored> last = jdbc.sql("SELECT " + COLUMNS + " FROM signatures WHERE tenant_id = :tenant ORDER BY seq DESC LIMIT 1")
                .param("tenant", tenant)
                .query((rs, row) -> stored(tenant, rs))
                .optional();
        String comment = decision.comment() == null || decision.comment().isBlank() ? null : decision.comment().strip();
        SignedEntry entry = new SignedEntry(tenant, last.map(s -> s.entry().seq() + 1).orElse(1L), decision.documentId(),
                decision.versionNumber(), decision.versionSha256(), decision.reviewId(), decision.taskId(), decision.step(),
                decision.approved() ? "APPROVED" : "REJECTED", decision.signer(),
                decision.decidedAt().truncatedTo(ChronoUnit.MICROS),
                comment == null ? null : SignedEntry.sha256Hex(comment.getBytes(StandardCharsets.UTF_8)),
                last.map(Stored::hash).orElse(SignedEntry.GENESIS));
        byte[] canonical = entry.canonicalBytes();
        String hash = SignedEntry.sha256Hex(canonical);
        String signature = Base64.getEncoder().encodeToString(keys.sign(canonical));
        jdbc.sql("""
                INSERT INTO signatures (tenant_id, seq, document_id, version_number, version_sha256, review_id, task_id, step,
                                        decision, signer, signed_at, comment_sha256, previous_hash, hash, key_id, signature)
                VALUES (:tenant, :seq, :document, :version, :sha256, :review, :task, :step,
                        :decision, :signer, :signedAt, :comment, :previous, :hash, :keyId, :signature)
                """)
                .param("tenant", tenant)
                .param("seq", entry.seq())
                .param("document", entry.documentId())
                .param("version", entry.versionNumber())
                .param("sha256", entry.versionSha256())
                .param("review", entry.reviewId())
                .param("task", entry.taskId())
                .param("step", entry.step())
                .param("decision", entry.decision())
                .param("signer", entry.signer())
                .param("signedAt", OffsetDateTime.ofInstant(entry.signedAt(), ZoneOffset.UTC))
                .param("comment", entry.commentSha256(), java.sql.Types.VARCHAR)
                .param("previous", entry.previousHash())
                .param("hash", hash)
                .param("keyId", keys.currentKeyId())
                .param("signature", signature)
                .update();
        return view(new Stored(entry, hash, keys.currentKeyId(), signature), null);
    }

    /** A review's signed decisions in order, each checked (its content, signature and link to the entry before it). */
    public List<SignatureView> forReview(String tenantId, long reviewId) {
        List<Stored> entries = jdbc.sql("SELECT " + COLUMNS
                        + " FROM signatures WHERE tenant_id = :tenant AND review_id = :review ORDER BY seq")
                .param("tenant", tenantId).param("review", reviewId)
                .query((rs, row) -> stored(tenantId, rs))
                .list();
        Map<Long, String> previousHashes = new HashMap<>();
        List<Long> previousSeqs = entries.stream().map(s -> s.entry().seq() - 1).filter(seq -> seq >= 1).toList();
        if (!previousSeqs.isEmpty()) {
            jdbc.sql("SELECT seq, hash FROM signatures WHERE tenant_id = :tenant AND seq IN (:seqs)")
                    .param("tenant", tenantId).param("seqs", previousSeqs)
                    .query((RowCallbackHandler) rs -> previousHashes.put(rs.getLong("seq"), rs.getString("hash")));
        }
        List<SignatureView> views = new ArrayList<>();
        for (Stored stored : entries) {
            long seq = stored.entry().seq();
            String expectedPrevious = seq == 1 ? SignedEntry.GENESIS : previousHashes.get(seq - 1);
            Problem problem = expectedPrevious == null
                    ? new Problem(seq - 1, "missing", "Entry " + (seq - 1) + ", the one before this decision, is missing.")
                    : check(stored, seq, expectedPrevious);
            views.add(view(stored, problem));
        }
        return views;
    }

    /** Checks the tenant's whole chain, from the first entry; stops at the first problem. */
    public ChainReport verifyChain(String tenantId) {
        long expectedSeq = 1;
        String expectedPrevious = SignedEntry.GENESIS;
        long checked = 0;
        while (true) {
            List<Stored> page = jdbc.sql("SELECT " + COLUMNS + " FROM signatures WHERE tenant_id = :tenant AND seq >= :from "
                    + "ORDER BY seq LIMIT :limit")
                    .param("tenant", tenantId).param("from", expectedSeq).param("limit", PAGE)
                    .query((rs, row) -> stored(tenantId, rs))
                    .list();
            if (page.isEmpty()) {
                return new ChainReport(true, checked, checked == 0 ? null : expectedSeq - 1,
                        checked == 0 ? null : expectedPrevious, null, clock.instant());
            }
            for (Stored stored : page) {
                Problem problem = check(stored, expectedSeq, expectedPrevious);
                if (problem != null) {
                    return new ChainReport(false, checked, null, null, problem, clock.instant());
                }
                checked++;
                expectedSeq++;
                expectedPrevious = stored.hash();
            }
        }
    }

    public List<KeyView> keys() {
        return keys.publicKeys().stream()
                .map(key -> new KeyView(key.keyId(), key.algorithm(), key.publicKeyPem(), key.createdAt(), key.current()))
                .toList();
    }

    /** What's wrong with one entry, given the number and previous hash it should have; null if nothing. */
    private Problem check(Stored stored, long expectedSeq, String expectedPrevious) {
        long seq = stored.entry().seq();
        if (seq != expectedSeq) {
            return new Problem(expectedSeq, "missing", "Entry " + expectedSeq + " is missing: the chain jumps to " + seq + ".");
        }
        if (!stored.entry().hash().equals(stored.hash())) {
            return new Problem(seq, "altered", "Entry " + seq + " doesn't match its hash: it was changed after it was signed.");
        }
        if (!stored.entry().previousHash().equals(expectedPrevious)) {
            return new Problem(seq, "link_broken", "Entry " + seq + " doesn't point at the entry before it: an earlier entry "
                    + "was changed, removed or inserted.");
        }
        if (!keys.knows(stored.keyId())) {
            return new Problem(seq, "unknown_key", "Entry " + seq + " was signed with key " + stored.keyId()
                    + ", which isn't one of this server's keys.");
        }
        byte[] signature;
        try {
            signature = Base64.getDecoder().decode(stored.signature());
        } catch (IllegalArgumentException e) {
            signature = new byte[0];
        }
        if (!keys.verify(stored.keyId(), stored.entry().canonicalBytes(), signature)) {
            return new Problem(seq, "bad_signature", "Entry " + seq + "'s signature doesn't match its content and key.");
        }
        return null;
    }

    private static Stored stored(String tenantId, ResultSet rs) throws SQLException {
        SignedEntry entry = new SignedEntry(tenantId, rs.getLong("seq"), rs.getLong("document_id"), rs.getInt("version_number"),
                rs.getString("version_sha256"), rs.getLong("review_id"), rs.getLong("task_id"), rs.getInt("step"),
                rs.getString("decision"), rs.getString("signer"), rs.getObject("signed_at", OffsetDateTime.class).toInstant(),
                rs.getString("comment_sha256"), rs.getString("previous_hash"));
        return new Stored(entry, rs.getString("hash"), rs.getString("key_id"), rs.getString("signature"));
    }

    private static SignatureView view(Stored stored, Problem problem) {
        SignedEntry e = stored.entry();
        return new SignatureView(e.seq(), e.documentId(), e.versionNumber(), e.versionSha256(), e.reviewId(), e.taskId(),
                e.step(), e.decision(), e.signer(), e.signedAt(), e.commentSha256(), e.previousHash(), stored.hash(),
                stored.keyId(), stored.signature(), problem == null, problem);
    }
}
