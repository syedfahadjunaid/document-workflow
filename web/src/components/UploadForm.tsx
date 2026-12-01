import { useId, useRef, useState, type FormEvent } from "react";

import { ApiError } from "../api/client";
import { useUpload } from "../api/hooks";
import type { DocumentDetail } from "../api/types";
import { titleFromFileName, type UploadStep, type UploadTarget } from "../lib/upload";
import { Button, ErrorText, Field, inputClass } from "./ui";

const STEP_LABEL: Record<UploadStep, string> = {
  hashing: "Computing the file's fingerprint (SHA-256)…",
  starting: "Asking for an upload link…",
  uploading: "Uploading straight to storage…",
  verifying: "Verifying the file on the server…",
};

/**
 * Upload a new document into a folder, or a new version of a document. The file goes straight to
 * object storage; the server then checks it byte for byte against the declared SHA-256.
 */
export function UploadForm({ target, onUploaded }: {
  target: { kind: "newDocument"; folderId: number } | { kind: "newVersion"; documentId: number; basedOnVersion: number };
  onUploaded?: (document: DocumentDetail) => void;
}) {
  const id = useId();
  const form = useRef<HTMLFormElement>(null);
  const [file, setFile] = useState<File | null>(null);
  const [title, setTitle] = useState("");
  const [comment, setComment] = useState("");
  const [step, setStep] = useState<UploadStep | null>(null);
  const upload = useUpload(setStep);

  const submit = (event: FormEvent) => {
    event.preventDefault();
    if (!file) return;
    const uploadTarget: UploadTarget = target.kind === "newDocument"
      ? { kind: "newDocument", folderId: target.folderId, title: title.trim() || titleFromFileName(file.name) }
      : target;
    upload.mutate({ file, target: uploadTarget, comment: comment.trim() || undefined }, {
      onSuccess: (document) => {
        setFile(null);
        setTitle("");
        setComment("");
        form.current?.reset();
        onUploaded?.(document);
      },
      onSettled: () => setStep(null),
    });
  };

  const error = upload.error;
  const stale = error instanceof ApiError && error.code === "stale_version";
  return (
    <form ref={form} onSubmit={submit} className="space-y-3" aria-label={target.kind === "newDocument" ? "Upload a document" : "Upload a new version"}>
      <Field id={`${id}-file`} label="File" error={error instanceof ApiError ? error.messageFor("sizeBytes") ?? error.messageFor("mimeType") : undefined}>
        <input
          id={`${id}-file`}
          type="file"
          className="mt-1 block w-full text-sm file:mr-3 file:rounded-md file:border-0 file:bg-indigo-50 file:px-3 file:py-1.5 file:text-sm file:font-medium file:text-indigo-800 hover:file:bg-indigo-100"
          accept=".pdf,.docx,.xlsx,.pptx,.doc,.xls,.txt,.md,.csv,.png,.jpg,.jpeg"
          onChange={(e) => setFile(e.target.files?.[0] ?? null)}
        />
      </Field>
      {target.kind === "newDocument" && (
        <Field id={`${id}-title`} label="Title" error={error instanceof ApiError ? error.messageFor("title") : undefined}>
          <input
            id={`${id}-title`}
            className={inputClass}
            value={title}
            placeholder={file ? titleFromFileName(file.name) : "Defaults to the file name"}
            maxLength={200}
            onChange={(e) => setTitle(e.target.value)}
          />
        </Field>
      )}
      <Field id={`${id}-comment`} label="Comment (optional)">
        <input id={`${id}-comment`} className={inputClass} value={comment} maxLength={1000} onChange={(e) => setComment(e.target.value)} />
      </Field>
      {step && <p role="status" className="text-sm text-indigo-700">{STEP_LABEL[step]}</p>}
      {error && !step && (
        <ErrorText error={stale ? new Error(`${error.message} Reload the page to see the latest version.`) : error} />
      )}
      <Button type="submit" disabled={!file || upload.isPending}>
        {target.kind === "newDocument" ? "Upload document" : `Upload as version ${target.basedOnVersion + 1}`}
      </Button>
    </form>
  );
}
