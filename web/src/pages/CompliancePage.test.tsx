import { render, screen } from "@testing-library/react";
import { describe, expect, it } from "vitest";

import type { SignatureView } from "../api/types";
import { SignedDecisionsView } from "../components/SignedDecisions";
import { ChainReportView } from "./CompliancePage";

describe("ChainReportView", () => {
  it("shows an intact chain with its head hash to note down", () => {
    render(<ChainReportView report={{ intact: true, entries: 12, headSeq: 12, headHash: "f".repeat(64), firstProblem: null,
      checkedAt: "2026-11-24T10:00:00Z" }} />);
    expect(screen.getByRole("status")).toHaveTextContent("Intact: all 12 entries check out.");
    expect(screen.getByText("f".repeat(64))).toBeInTheDocument();
  });

  it("raises the alarm at the first broken link", () => {
    render(<ChainReportView report={{ intact: false, entries: 4, headSeq: null, headHash: null,
      firstProblem: { seq: 5, kind: "missing", message: "Entry 5 is missing" }, checkedAt: "2026-11-24T10:00:00Z" }} />);
    const alert = screen.getByRole("alert");
    expect(alert).toHaveTextContent("Broken at entry #5");
    expect(alert).toHaveTextContent("An entry was removed: entry #5 is missing from the chain.");
  });
});

describe("SignedDecisionsView", () => {
  const signed: SignatureView = {
    seq: 31, documentId: 1, versionNumber: 3, versionSha256: "a".repeat(64), reviewId: 6, taskId: 9, step: 2, decision: "APPROVED",
    signer: "dora", signedAt: "2026-11-24T09:00:00Z", commentSha256: null, previousHash: "0".repeat(64), hash: "b".repeat(64),
    keyId: "ed25519-0011223344556677", signature: "c2ln", valid: true, problem: null,
  };

  it("lists the signed decisions and links the certificate", () => {
    render(<SignedDecisionsView reviewId={6} signatures={[signed]} />);
    expect(screen.getByRole("status")).toHaveTextContent("1 signed decision, all valid.");
    expect(screen.getByText(/#31 · dora approved step 2/)).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "Download the certificate of review 6" })).toHaveAttribute("href", "/api/reviews/6/certificate");
  });

  it("says which decision doesn't check out", () => {
    render(<SignedDecisionsView reviewId={6} signatures={[{ ...signed, valid: false,
      problem: { seq: 31, kind: "bad_signature", message: "" } }]} />);
    expect(screen.getByRole("status")).toHaveTextContent("DON'T check out");
    expect(screen.getByText(/Entry #31's signature doesn't match its content/)).toBeInTheDocument();
  });
});
