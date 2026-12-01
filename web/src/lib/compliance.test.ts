import { describe, expect, it } from "vitest";

import type { LegalHold, RetentionPolicy, SignatureView } from "../api/types";
import { describeDeletion, describePolicy, describeProblem, holdTarget, signaturesSummary } from "./compliance";

const policy: RetentionPolicy = { folderId: 3, folderName: "Policies", keepReplacedDays: 30, updatedBy: "alice", updatedAt: "2026-11-24T09:00:00Z" };

function signature(valid: boolean): SignatureView {
  return {
    seq: 7, documentId: 1, versionNumber: 2, versionSha256: "a".repeat(64), reviewId: 4, taskId: 9, step: 1, decision: "APPROVED",
    signer: "dora", signedAt: "2026-11-24T09:00:00Z", commentSha256: null, previousHash: "0".repeat(64), hash: "b".repeat(64),
    keyId: "ed25519-0011223344556677", signature: "c2ln", valid,
    problem: valid ? null : { seq: 7, kind: "altered", message: "changed" },
  };
}

const hold: LegalHold = {
  id: 1, target: "FOLDER", folderId: 3, documentId: null, targetName: "Litigation", reason: "Case 17", placedBy: "alice",
  placedAt: "2026-11-24T09:00:00Z", releasedBy: null, releasedAt: null, releaseReason: null,
};

describe("compliance texts", () => {
  it("says where a policy comes from", () => {
    expect(describePolicy(policy, 3)).toBe("Replaced versions' files are deleted 30 days after they were replaced (set on this folder).");
    expect(describePolicy(policy, 8)).toContain('inherited from "Policies"');
    expect(describePolicy(null)).toBe("No retention policy: replaced versions are kept.");
  });

  it("explains each kind of broken link", () => {
    expect(describeProblem({ seq: 12, kind: "missing", message: "" })).toBe("An entry was removed: entry #12 is missing from the chain.");
    expect(describeProblem({ seq: 12, kind: "altered", message: "" })).toMatch(/^Entry #12 was changed after it was signed/);
    expect(describeProblem({ seq: 3, kind: "unknown_key", message: "" })).toContain("signing key this server doesn't have");
  });

  it("sums up a review's signatures", () => {
    expect(signaturesSummary([signature(true), signature(true)])).toBe("2 signed decisions, all valid.");
    expect(signaturesSummary([signature(true), signature(false)])).toBe("1 of 2 signed decisions DON'T check out: the record was tampered with.");
    expect(signaturesSummary([])).toBe("No signed decisions.");
  });

  it("puts a legal hold before the schedule", () => {
    const deletion = { versionNumber: 1, replacedAt: "2026-11-24T09:00:00Z", deleteAfter: "2026-12-24T09:00:00Z" };
    expect(describeDeletion(deletion, [hold])).toBe("v1: kept while on legal hold");
    expect(describeDeletion({ ...deletion, deleteAfter: null }, [])).toBe("v1: kept (no policy)");
    expect(describeDeletion(deletion, [])).toMatch(/^v1: file deleted after /);
    expect(holdTarget(hold)).toBe('folder "Litigation"');
  });
});
