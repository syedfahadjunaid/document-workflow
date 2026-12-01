package com.docflow.signatures;

import java.time.Instant;

/** What the signatures module hands out: to the workflow module (certificates) and over HTTP. */
public final class SignatureDtos {

    private SignatureDtos() {}

    /**
     * A review decision to sign.
     *
     * @param approved true for an approval, false for a rejection
     * @param comment  the decision's comment (only its hash is signed), or null
     */
    public record Decision(String tenantId, long documentId, int versionNumber, String versionSha256, long reviewId,
            long taskId, int step, boolean approved, String signer, Instant decidedAt, String comment) {}

    /**
     * One signed decision, as stored, with the outcome of checking it.
     *
     * @param valid   its hash matches its content, its signature matches its hash and key, and it
     *                links to the entry before it
     * @param problem what's wrong if not valid (see {@link Problem#kind()}), else null
     */
    public record SignatureView(long seq, long documentId, int versionNumber, String versionSha256, long reviewId, long taskId,
            int step, String decision, String signer, Instant signedAt, String commentSha256, String previousHash,
            String hash, String keyId, String signature, boolean valid, Problem problem) {}

    /**
     * The first thing wrong in a chain.
     *
     * @param seq  the entry where the chain breaks
     * @param kind {@code missing} (an entry was removed: the numbers skip), {@code altered} (its content
     *             doesn't match its hash), {@code link_broken} (it doesn't point at the entry before it),
     *             {@code unknown_key} (signed by a key we don't have), {@code bad_signature}
     */
    public record Problem(long seq, String kind, String message) {}

    /**
     * The result of checking a whole chain.
     *
     * @param intact  every entry checked out
     * @param entries how many entries were checked
     * @param headSeq the last entry's number (null: no entries yet)
     * @param headHash the last entry's hash: write it down somewhere else, and any later rewrite of
     *                 history shows (the chain would no longer lead to it)
     */
    public record ChainReport(boolean intact, long entries, Long headSeq, String headHash, Problem firstProblem,
            Instant checkedAt) {}

    /** A public key, for verifying signatures elsewhere. */
    public record KeyView(String keyId, String algorithm, String publicKeyPem, Instant createdAt, boolean current) {}
}
