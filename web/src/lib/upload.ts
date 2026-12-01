import { ApiError, apiFetch, toApiError } from "../api/client";
import type { DocumentDetail, StartedUpload } from "../api/types";

/**
 * Uploading a file, as the API designed it: the bytes go straight to object storage, never
 * through the API.
 *
 *  1. hash   the file's SHA-256, computed here with the browser's Web Crypto API;
 *  2. start  POST /api/uploads with name, type, size and hash: the API checks permissions and
 *            limits and returns a short-lived signed URL for exactly this file (or says the
 *            content is already stored, and nothing needs uploading);
 *  3. PUT    the bytes to that URL, with the signed headers (the store refuses other bytes);
 *  4. finish POST /api/uploads/{id}/complete: the API re-hashes what arrived and records the version.
 */

export type UploadTarget =
  | { kind: "newDocument"; folderId: number; title: string }
  | { kind: "newVersion"; documentId: number; basedOnVersion: number };

export type UploadStep = "hashing" | "starting" | "uploading" | "verifying";

/** SHA-256 of the file, lowercase hex. Web Crypto works on http://localhost (a secure context). */
export async function sha256Hex(data: Blob): Promise<string> {
  const digest = await crypto.subtle.digest("SHA-256", await data.arrayBuffer());
  return Array.from(new Uint8Array(digest), (byte) => byte.toString(16).padStart(2, "0")).join("");
}

/** The browser leaves the type empty for some files (often .md, .csv on Windows): guess from the extension. */
export function mimeTypeOf(file: { name: string; type: string }): string {
  if (file.type) return file.type;
  const extension = file.name.toLowerCase().split(".").pop() ?? "";
  const byExtension: Record<string, string> = {
    md: "text/markdown",
    markdown: "text/markdown",
    txt: "text/plain",
    csv: "text/csv",
    pdf: "application/pdf",
    docx: "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
    xlsx: "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
    pptx: "application/vnd.openxmlformats-officedocument.presentationml.presentation",
  };
  return byExtension[extension] ?? "application/octet-stream";
}

/** "Travel policy v2.pdf" -> "Travel policy v2" (a default title for a new document). */
export function titleFromFileName(name: string): string {
  const dot = name.lastIndexOf(".");
  return (dot > 0 ? name.slice(0, dot) : name).trim();
}

export async function uploadFile(
  file: File,
  target: UploadTarget,
  onStep: (step: UploadStep) => void = () => {},
  comment?: string,
): Promise<DocumentDetail> {
  onStep("hashing");
  const sha256 = await sha256Hex(file);

  onStep("starting");
  const body = {
    ...(target.kind === "newDocument"
      ? { folderId: target.folderId, title: target.title }
      : { documentId: target.documentId, basedOnVersion: target.basedOnVersion }),
    fileName: file.name,
    mimeType: mimeTypeOf(file),
    sizeBytes: file.size,
    sha256,
    ...(comment ? { comment } : {}),
  };
  const started = await apiFetch<StartedUpload>("/api/uploads", { method: "POST", body });

  if (!started.alreadyStored && started.uploadUrl) {
    onStep("uploading");
    const response = await fetch(started.uploadUrl, {
      method: "PUT",
      headers: started.uploadHeaders, // signed: must be sent exactly as given
      body: file,
      credentials: "omit", // the store doesn't need (or get) the app's session cookie
    });
    if (!response.ok) {
      throw response.status === 400 || response.status === 403
        ? new ApiError(response.status, "The storage service refused the file (it changed while uploading?). Try again.")
        : await toApiError(response);
    }
  }

  onStep("verifying");
  return apiFetch<DocumentDetail>(`/api/uploads/${started.uploadId}/complete`, { method: "POST" });
}
