import type { DocumentSearchStatus, TextStatus } from "../api/types";

/** What a file's text status means for search, in words. */
export function describeTextStatus(status: TextStatus, failure?: string | null): string {
  switch (status) {
    case "PENDING":
      return "Text not read yet: only the title and file name are searchable for now.";
    case "DONE":
      return "The file's text is searchable.";
    case "EMPTY":
      return "No text in this file (images and scans aren't read): only the title and file name are searchable.";
    case "FAILED":
      if (failure === "quarantined") return "The virus scanner flagged this file, so its text isn't read: only the title and file name are searchable.";
      return failure === "gave_up"
        ? "The text extractor couldn't be reached, so it gave up: only the title and file name are searchable."
        : "The file couldn't be read (damaged or encrypted?): only the title and file name are searchable.";
    case "PURGED":
      return "The file was deleted by a retention policy, and its text with it.";
  }
}

/** One line for the document page, e.g. "Searchable · 12,345 characters" or "Being indexed…". */
export function describeSearchStatus(status: DocumentSearchStatus): string {
  const parts: string[] = [];
  switch (status.textStatus) {
    case "PENDING":
      parts.push("Reading the text…");
      break;
    case "DONE":
      parts.push(`Text searchable · ${(status.characters ?? 0).toLocaleString()} characters`);
      if (status.truncated) parts.push("only the beginning (very long file)");
      break;
    case "EMPTY":
      parts.push("No text in the file");
      break;
    case "FAILED":
      parts.push(status.failure === "gave_up" ? "Text extraction gave up"
        : status.failure === "quarantined" ? "File quarantined: text not read" : "File couldn't be read");
      break;
    case "PURGED":
      parts.push("File deleted by retention");
      break;
  }
  if (status.indexPending) parts.push("latest change being indexed…");
  return parts.join(" · ");
}

/** "1–20 of 57" for a page of results (pages count from 0). */
export function resultRange(page: number, size: number, total: number): string {
  if (total === 0) return "No results";
  const first = page * size + 1;
  const last = Math.min(total, (page + 1) * size);
  return `${first.toLocaleString()}–${last.toLocaleString()} of ${total.toLocaleString()}`;
}
