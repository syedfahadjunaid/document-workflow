package com.docflow.signatures;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;

/**
 * One entry of a tenant's signature chain, and its canonical form: the exact text that is hashed
 * and signed. Anyone with the entry's fields and the public key can redo both, so the format is
 * fixed and versioned ("v1"), one {@code name: value} per line, and no value may contain a line
 * break (that would make two different entries print the same).
 *
 * <pre>
 * DocFlow signed decision v1
 * tenant: acme
 * seq: 12
 * document: 34
 * version: 3
 * version-sha256: 9f86d0...
 * review: 56
 * task: 78
 * step: 2
 * decision: APPROVED
 * signer: dora
 * signed-at: 2026-11-24T09:13:08.095840Z
 * comment-sha256: none
 * previous-hash: 4b227777...
 * </pre>
 *
 * {@code hash} = SHA-256 of that text (hex); {@code signature} = Ed25519 over the same bytes. The
 * time is in microseconds, which is what Postgres stores, so it reads back identically.
 */
record SignedEntry(String tenantId, long seq, long documentId, int versionNumber, String versionSha256, long reviewId,
        long taskId, int step, String decision, String signer, Instant signedAt, String commentSha256, String previousHash) {

    static final String GENESIS = "0".repeat(64);

    SignedEntry {
        for (String value : new String[] {tenantId, versionSha256, decision, signer, commentSha256, previousHash}) {
            if (value != null && (value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0)) {
                throw new IllegalArgumentException("A signed value can't contain a line break");
            }
        }
    }

    String canonical() {
        return "DocFlow signed decision v1\n"
                + "tenant: " + tenantId + "\n"
                + "seq: " + seq + "\n"
                + "document: " + documentId + "\n"
                + "version: " + versionNumber + "\n"
                + "version-sha256: " + versionSha256 + "\n"
                + "review: " + reviewId + "\n"
                + "task: " + taskId + "\n"
                + "step: " + step + "\n"
                + "decision: " + decision + "\n"
                + "signer: " + signer + "\n"
                + "signed-at: " + signedAt + "\n"
                + "comment-sha256: " + (commentSha256 == null ? "none" : commentSha256) + "\n"
                + "previous-hash: " + previousHash + "\n";
    }

    byte[] canonicalBytes() {
        return canonical().getBytes(StandardCharsets.UTF_8);
    }

    String hash() {
        return sha256Hex(canonicalBytes());
    }

    static String sha256Hex(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("Every Java runtime has SHA-256", e);
        }
    }
}
