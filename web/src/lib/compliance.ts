import type { ChainProblem, LegalHold, RetentionPolicy, ScheduledDeletion, SignatureView } from "../api/types";
import { formatDateTime } from "./format";

/** What a broken link in the signature chain means, in plain words. */
export function describeProblem(problem: ChainProblem): string {
  const where = `entry #${problem.seq}`;
  switch (problem.kind) {
    case "missing":
      return `An entry was removed: ${where} is missing from the chain.`;
    case "altered":
      return `${capitalize(where)} was changed after it was signed (its content no longer matches its hash).`;
    case "link_broken":
      return `${capitalize(where)} no longer follows the entry before it: something earlier was changed, removed or inserted.`;
    case "unknown_key":
      return `${capitalize(where)} claims a signing key this server doesn't have.`;
    case "bad_signature":
      return `${capitalize(where)}'s signature doesn't match its content: it wasn't signed by this server as it reads now.`;
  }
}

/** "All 3 signed decisions check out" or how many don't. */
export function signaturesSummary(signatures: SignatureView[]): string {
  if (signatures.length === 0) return "No signed decisions.";
  const invalid = signatures.filter((s) => !s.valid).length;
  const noun = signatures.length === 1 ? "signed decision" : "signed decisions";
  return invalid === 0
    ? `${signatures.length} ${noun}, all valid.`
    : `${invalid} of ${signatures.length} ${noun} DON'T check out: the record was tampered with.`;
}

/** The retention that applies, in words; {@code here} is the folder being looked at, if any. */
export function describePolicy(policy: RetentionPolicy | null, here?: number): string {
  if (!policy) return "No retention policy: replaced versions are kept.";
  const days = policy.keepReplacedDays === 1 ? "1 day" : `${policy.keepReplacedDays} days`;
  const source = policy.folderId === here ? "set on this folder" : `inherited from "${policy.folderName}"`;
  return `Replaced versions' files are deleted ${days} after they were replaced (${source}).`;
}

/** When a replaced version's file goes, or why it doesn't. */
export function describeDeletion(deletion: ScheduledDeletion, holds: LegalHold[]): string {
  if (holds.length > 0) return `v${deletion.versionNumber}: kept while on legal hold`;
  if (!deletion.deleteAfter) return `v${deletion.versionNumber}: kept (no policy)`;
  return `v${deletion.versionNumber}: file deleted after ${formatDateTime(deletion.deleteAfter)}`;
}

/** Where a hold sits, e.g. 'folder "Litigation"'. */
export function holdTarget(hold: LegalHold): string {
  return `${hold.target === "FOLDER" ? "folder" : "document"} "${hold.targetName}"`;
}

function capitalize(text: string): string {
  return text.charAt(0).toUpperCase() + text.slice(1);
}
