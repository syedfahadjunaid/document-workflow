import { keepPreviousData, useMutation, useQuery, useQueryClient } from "@tanstack/react-query";

import { uploadFile, type UploadStep, type UploadTarget } from "../lib/upload";
import { apiFetch, query } from "./client";
import type {
  Acl,
  AclEntry,
  AuditEvent,
  ChainReport,
  Dashboard,
  DirectoryOverview,
  DocumentDetail,
  DocumentRetention,
  DocumentReviews,
  DocumentSearchStatus,
  DocumentStatus,
  DocumentSummary,
  Folder,
  FolderRetention,
  FolderTree,
  LegalHold,
  Me,
  MyTask,
  RebuildResult,
  RetentionRunResult,
  Review,
  SearchIndexStatus,
  ScanSummary,
  SearchResults,
  SignatureView,
  SigningKey,
  WorkflowDefinition,
} from "./types";

/**
 * All server data goes through these TanStack Query hooks: cached, de-duplicated, and refreshed
 * after every change. Query keys start with the resource name, so a mutation can invalidate
 * what it touched.
 */

// ---- queries ------------------------------------------------------------------------------------

export const useMe = () => useQuery({ queryKey: ["me"], queryFn: () => apiFetch<Me>("/api/me"), retry: false });

export const useFolderTree = () => useQuery({ queryKey: ["folders"], queryFn: () => apiFetch<FolderTree>("/api/folders") });

export const useFolder = (id: number) =>
  useQuery({ queryKey: ["folders", id], queryFn: () => apiFetch<Folder>(`/api/folders/${id}`) });

export const useAcl = (folderId: number) =>
  useQuery({ queryKey: ["folders", folderId, "acl"], queryFn: () => apiFetch<Acl>(`/api/folders/${folderId}/acl`) });

export const useFolderDocuments = (folderId: number, includeArchived: boolean) =>
  useQuery({
    queryKey: ["documents", "folder", folderId, includeArchived],
    queryFn: () => apiFetch<DocumentSummary[]>(`/api/folders/${folderId}/documents${query({ includeArchived })}`),
  });

export const useDocumentSearch = (text: string) =>
  useQuery({
    queryKey: ["documents", "search", text],
    queryFn: () => apiFetch<DocumentSummary[]>(`/api/documents${query({ q: text, limit: 20 })}`),
  });

export const useDocument = (id: number) =>
  useQuery({ queryKey: ["documents", id], queryFn: () => apiFetch<DocumentDetail>(`/api/documents/${id}`) });

export const useDocumentHistory = (id: number) =>
  useQuery({ queryKey: ["documents", id, "history"], queryFn: () => apiFetch<AuditEvent[]>(`/api/documents/${id}/history`) });

export const useAudit = (beforeId?: number) =>
  useQuery({
    queryKey: ["audit", beforeId ?? null],
    queryFn: () => apiFetch<AuditEvent[]>(`/api/audit${query({ beforeId, limit: 50 })}`),
  });

export const useDocumentReviews = (documentId: number) =>
  useQuery({
    queryKey: ["reviews", documentId],
    queryFn: () => apiFetch<DocumentReviews>(`/api/documents/${documentId}/reviews`),
  });

/** The signed-in user's open review tasks; refreshed every 30 s so new assignments show up. */
export const useMyTasks = () =>
  useQuery({ queryKey: ["tasks"], queryFn: () => apiFetch<MyTask[]>("/api/tasks"), refetchInterval: 30_000 });

export const useWorkflowDefinitions = () =>
  useQuery({ queryKey: ["workflows"], queryFn: () => apiFetch<WorkflowDefinition[]>("/api/workflow-definitions") });

/** Full-text search; the previous page stays on screen while the next one loads. */
export const useSearch = (q: string, status: DocumentStatus | undefined, page: number) =>
  useQuery({
    queryKey: ["search", q, status ?? null, page],
    queryFn: () => apiFetch<SearchResults>(`/api/search${query({ q, status, page, size: 20 })}`),
    placeholderData: keepPreviousData,
  });

/** Where a document stands with search; polls while its text is being read or its change indexed. */
export const useDocumentSearchStatus = (documentId: number) =>
  useQuery({
    queryKey: ["documents", documentId, "search-status"],
    queryFn: () => apiFetch<DocumentSearchStatus>(`/api/documents/${documentId}/search-status`),
    refetchInterval: (q) => (q.state.data && (q.state.data.textStatus === "PENDING" || q.state.data.indexPending) ? 3000 : false),
  });

/** The tenant's index (admins only: the server answers 403 to anyone else). */
export const useSearchIndex = (enabled: boolean) =>
  useQuery({ queryKey: ["search-index"], queryFn: () => apiFetch<SearchIndexStatus>("/api/search/index"), enabled });

/** A review's signed decisions, each checked by the server against its content, key and chain. */
export const useReviewSignatures = (reviewId: number) =>
  useQuery({
    queryKey: ["reviews", "signatures", reviewId],
    queryFn: () => apiFetch<SignatureView[]>(`/api/reviews/${reviewId}/signatures`),
  });

/** Checks the whole signature chain (admins, auditors); runs when asked to (refetch), not on page load. */
export const useChainCheck = () =>
  useQuery({ queryKey: ["signatures", "verify"], queryFn: () => apiFetch<ChainReport>("/api/signatures/verify"), enabled: false });

export const useSigningKeys = () =>
  useQuery({ queryKey: ["signatures", "keys"], queryFn: () => apiFetch<SigningKey[]>("/api/signatures/keys") });

export const useFolderRetention = (folderId: number) =>
  useQuery({ queryKey: ["retention", "folder", folderId], queryFn: () => apiFetch<FolderRetention>(`/api/folders/${folderId}/retention`) });

export const useDocumentRetention = (documentId: number) =>
  useQuery({
    queryKey: ["retention", "document", documentId],
    queryFn: () => apiFetch<DocumentRetention>(`/api/documents/${documentId}/retention`),
  });

/** Legal holds of the tenant (admins and auditors). */
export const useLegalHolds = (includeReleased: boolean, enabled = true) =>
  useQuery({
    queryKey: ["retention", "holds", includeReleased],
    queryFn: () => apiFetch<LegalHold[]>(`/api/legal-holds${query({ includeReleased })}`),
    enabled,
  });

/** The company's people, groups and roles, for the workflow designer's pickers (admins). */
export const useDirectory = (enabled: boolean) =>
  useQuery({ queryKey: ["directory"], queryFn: () => apiFetch<DirectoryOverview>("/api/directory"), enabled, staleTime: 60_000 });

/** Every published version of one workflow, oldest first. */
export const useWorkflowVersions = (key: string, enabled = true) =>
  useQuery({
    queryKey: ["workflows", key, "versions"],
    queryFn: () => apiFetch<WorkflowDefinition[]>(`/api/workflow-definitions/${encodeURIComponent(key)}/versions`),
    enabled,
  });

export const useDashboard = (days: number, enabled = true) =>
  useQuery({
    queryKey: ["dashboard", days],
    queryFn: () => apiFetch<Dashboard>(`/api/dashboard${query({ days })}`),
    placeholderData: keepPreviousData,
    enabled,
  });

export const useScanSummary = () => useQuery({ queryKey: ["scans"], queryFn: () => apiFetch<ScanSummary>("/api/scans") });

// ---- mutations ----------------------------------------------------------------------------------

/** After any change, refresh what may have moved (lists, the document, its history, the audit trail). */
function useRefresh() {
  const queryClient = useQueryClient();
  return () => queryClient.invalidateQueries({ predicate: (q) => q.queryKey[0] !== "me" });
}

export function useCreateFolder() {
  const refresh = useRefresh();
  return useMutation({
    mutationFn: (body: { parentId: number | null; name: string }) => apiFetch<Folder>("/api/folders", { method: "POST", body }),
    onSuccess: refresh,
  });
}

export function useRenameFolder(id: number) {
  const refresh = useRefresh();
  return useMutation({
    mutationFn: (body: { name: string; version: number }) => apiFetch<Folder>(`/api/folders/${id}`, { method: "PUT", body }),
    onSuccess: refresh,
  });
}

export function useSaveAcl(folderId: number) {
  const refresh = useRefresh();
  return useMutation({
    mutationFn: (body: { inheritAcl: boolean; version: number; entries: AclEntry[] }) =>
      apiFetch<Acl>(`/api/folders/${folderId}/acl`, { method: "PUT", body }),
    onSuccess: refresh,
  });
}

export function useRenameDocument(id: number) {
  const refresh = useRefresh();
  return useMutation({
    mutationFn: (body: { title: string; version: number }) =>
      apiFetch<DocumentDetail>(`/api/documents/${id}`, { method: "PUT", body }),
    onSuccess: refresh,
  });
}

export function useDocumentAction(id: number) {
  const refresh = useRefresh();
  return useMutation({
    mutationFn: ({ action, version }: { action: "archive" | "restore"; version: number }) =>
      apiFetch<DocumentDetail>(`/api/documents/${id}/actions/${action}`, { method: "POST", body: { version } }),
    onSuccess: refresh,
  });
}

export function useUpload(onStep?: (step: UploadStep) => void) {
  const refresh = useRefresh();
  return useMutation({
    mutationFn: ({ file, target, comment }: { file: File; target: UploadTarget; comment?: string }) =>
      uploadFile(file, target, onStep, comment),
    onSuccess: refresh,
  });
}

export function useSubmitReview(documentId: number) {
  const refresh = useRefresh();
  return useMutation({
    mutationFn: (body: { workflowKey: string; documentVersion: number; comment?: string }) =>
      apiFetch<Review>(`/api/documents/${documentId}/reviews`, { method: "POST", body }),
    onSuccess: refresh,
  });
}

/** Approve or reject a task (a rejection needs a comment), or hand it to someone else. */
export function useTaskAction() {
  const refresh = useRefresh();
  return useMutation({
    mutationFn: ({ taskId, action, comment, to }: {
      taskId: number;
      action: "approve" | "reject" | "delegate";
      comment?: string;
      to?: string;
    }) =>
      apiFetch<Review>(`/api/tasks/${taskId}/${action}`, {
        method: "POST",
        body: action === "delegate" ? { to, comment } : { comment },
      }),
    onSuccess: refresh,
  });
}

export function useWithdrawReview() {
  const refresh = useRefresh();
  return useMutation({
    mutationFn: (reviewId: number) => apiFetch<Review>(`/api/reviews/${reviewId}/withdraw`, { method: "POST" }),
    onSuccess: refresh,
  });
}

/** Rebuilds the tenant's search index from the database (admins). Searches keep working meanwhile. */
export function useRebuildSearchIndex() {
  const refresh = useRefresh();
  return useMutation({
    mutationFn: () => apiFetch<RebuildResult>("/api/search/index/rebuild", { method: "POST" }),
    onSuccess: refresh,
  });
}

/** Sets (or changes) a folder's retention policy (admins). */
export function useSetRetentionPolicy(folderId: number) {
  const refresh = useRefresh();
  return useMutation({
    mutationFn: (keepReplacedDays: number) =>
      apiFetch<FolderRetention>(`/api/folders/${folderId}/retention`, { method: "PUT", body: { keepReplacedDays } }),
    onSuccess: refresh,
  });
}

export function useRemoveRetentionPolicy(folderId: number) {
  const refresh = useRefresh();
  return useMutation({
    mutationFn: () => apiFetch<null>(`/api/folders/${folderId}/retention`, { method: "DELETE" }),
    onSuccess: refresh,
  });
}

/** Places a legal hold on a folder or a document (admins). */
export function usePlaceHold() {
  const refresh = useRefresh();
  return useMutation({
    mutationFn: (body: { folderId?: number; documentId?: number; reason: string }) =>
      apiFetch<LegalHold>("/api/legal-holds", { method: "POST", body }),
    onSuccess: refresh,
  });
}

export function useReleaseHold() {
  const refresh = useRefresh();
  return useMutation({
    mutationFn: ({ holdId, reason }: { holdId: number; reason: string }) =>
      apiFetch<LegalHold>(`/api/legal-holds/${holdId}/release`, { method: "POST", body: { reason } }),
    onSuccess: refresh,
  });
}

/** Runs retention now for the admin's company, instead of waiting for the hourly job. */
export function useRunRetention() {
  const refresh = useRefresh();
  return useMutation({
    mutationFn: () => apiFetch<RetentionRunResult>("/api/retention/run", { method: "POST" }),
    onSuccess: refresh,
  });
}

type StepBody = import("../lib/designer").StepInput;

/** Publishes a new workflow (admins). */
export function useCreateWorkflow() {
  const refresh = useRefresh();
  return useMutation({
    mutationFn: (body: { key: string; name: string; steps: StepBody[] }) =>
      apiFetch<WorkflowDefinition>("/api/workflow-definitions", { method: "POST", body }),
    onSuccess: refresh,
  });
}

/** Publishes the next version of a workflow, based on the version the admin edited (409 if someone was quicker). */
export function usePublishWorkflowVersion(key: string) {
  const refresh = useRefresh();
  return useMutation({
    mutationFn: (body: { basedOnVersion: number; name: string; steps: StepBody[] }) =>
      apiFetch<WorkflowDefinition>(`/api/workflow-definitions/${encodeURIComponent(key)}`, { method: "PUT", body }),
    onSuccess: refresh,
  });
}
