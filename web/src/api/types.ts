/** The API's JSON shapes (see the Java DTOs: FolderDtos, DocumentDtos, AuditTrail.Event, MeController). */

export type Role = "ADMIN" | "AUDITOR" | "DIRECTOR";

export type Me = {
  username: string;
  displayName: string;
  tenantId: string;
  tenantName: string;
  roles: Role[];
  groups: string[];
};

export type Permission = "VIEW" | "EDIT" | "MANAGE";
export type PrincipalType = "USER" | "GROUP" | "ROLE";

export type Folder = {
  id: number;
  /** null for a root folder, or when the parent isn't visible to this user */
  parentId: number | null;
  name: string;
  inheritAcl: boolean;
  permission: Permission;
  version: number;
};

export type FolderTree = { canCreateRootFolders: boolean; folders: Folder[] };

export type AclEntry = { principalType: PrincipalType; principal: string; permission: Permission };
export type InheritedEntry = AclEntry & { folderId: number; folderName: string };

export type Acl = {
  folderId: number;
  folderName: string;
  inheritAcl: boolean;
  version: number;
  entries: AclEntry[];
  inherited: InheritedEntry[];
};

export type DocumentStatus = "DRAFT" | "IN_REVIEW" | "PUBLISHED" | "ARCHIVED";
export type DocumentActionName = "rename" | "archive" | "restore";

export type DocumentSummary = {
  id: number;
  folderId: number;
  title: string;
  status: DocumentStatus;
  owner: string;
  updatedAt: string;
  updatedBy: string;
  currentVersion: { number: number; fileName: string; mimeType: string; sizeBytes: number; createdAt: string };
};

export type Version = {
  number: number;
  fileName: string;
  mimeType: string;
  sizeBytes: number;
  sha256: string;
  comment: string | null;
  createdBy: string;
  createdAt: string;
  current: boolean;
  /** When retention deleted this version's file (null: it's there). The record stays. */
  deletedAt: string | null;
  /** What the virus scanner said about the file (null: no record) */
  scan: ScanView | null;
};

export type DocumentDetail = {
  id: number;
  folderId: number;
  title: string;
  status: DocumentStatus;
  owner: string;
  createdBy: string;
  createdAt: string;
  updatedBy: string;
  updatedAt: string;
  version: number;
  permission: Permission;
  /** What this user may do right now; the UI shows exactly these and re-derives nothing. */
  allowedActions: DocumentActionName[];
  canUploadVersion: boolean;
  currentVersionNumber: number;
  /** The version the last approved review published, or null. */
  publishedVersionNumber: number | null;
  versions: Version[];
};

export type StartedUpload = {
  uploadId: string;
  alreadyStored: boolean;
  uploadUrl: string | null;
  uploadHeaders: Record<string, string>;
  expiresAt: string;
};

export type AuditEvent = {
  id: number;
  occurredAt: string;
  actor: string;
  action: string;
  entityType: "FOLDER" | "DOCUMENT" | "UPLOAD" | "REVIEW" | "WORKFLOW";
  entityId: string;
  documentId: number | null;
  details: Record<string, unknown>;
};

// ---- review workflows (WorkflowDtos) -------------------------------------------------------------

export type ApproverType = "ROLE" | "GROUP" | "USER" | "OWNER_MANAGER";
export type ApproverRule = { type: ApproverType; value: string | null };
export type StepMode = "ANY" | "ALL" | "QUORUM";
export type TaskKind = "REGULAR" | "DELEGATED" | "ESCALATION";
export type TaskStatus = "PENDING" | "APPROVED" | "REJECTED" | "DELEGATED" | "EXPIRED" | "CLOSED";
export type ReviewStatus = "IN_PROGRESS" | "APPROVED" | "REJECTED" | "CANCELLED";
export type StepState = "WAITING" | "ACTIVE" | "APPROVED" | "REJECTED" | "SKIPPED";

export type ReviewTask = {
  id: number;
  assignee: string;
  kind: TaskKind;
  status: TaskStatus;
  delegatedTo: string | null;
  delegatedFrom: number | null;
  comment: string | null;
  createdAt: string;
  decidedAt: string | null;
};

export type ReviewStep = {
  number: number;
  name: string;
  approvers: ApproverRule;
  mode: StepMode;
  quorum: number | null;
  /** ISO-8601 duration, e.g. "PT48H" */
  dueIn: string | null;
  state: StepState;
  dueAt: string | null;
  escalated: boolean;
  tasks: ReviewTask[];
};

export type Review = {
  id: number;
  documentId: number;
  versionNumber: number;
  workflowKey: string;
  workflowVersion: number;
  workflowName: string;
  status: ReviewStatus;
  currentStep: number;
  submittedBy: string;
  submittedAt: string;
  submitComment: string | null;
  finishedAt: string | null;
  decidedBy: string | null;
  outcomeComment: string | null;
  steps: ReviewStep[];
  /** The signed-in user's open task in this review, if any. */
  myTaskId: number | null;
  canWithdraw: boolean;
};

export type WorkflowChoice = { key: string; version: number; name: string };

export type DocumentReviews = {
  canSubmit: boolean;
  workflows: WorkflowChoice[];
  current: Review | null;
  past: Review[];
};

export type MyTask = {
  taskId: number;
  reviewId: number;
  documentId: number;
  documentTitle: string;
  versionNumber: number;
  stepName: string;
  kind: TaskKind;
  assignedAt: string;
  dueAt: string | null;
};

export type WorkflowDefinition = {
  id: number;
  key: string;
  version: number;
  name: string;
  createdBy: string;
  createdAt: string;
  steps: {
    number: number;
    name: string;
    approvers: ApproverRule;
    mode: StepMode;
    quorum: number | null;
    dueIn: string | null;
    escalateTo: ApproverRule | null;
  }[];
};

// ---- search (SearchDtos) ----------------------------------------------------------------------------

/** How far the text extraction of a document's current file got. */
export type TextStatus = "PENDING" | "DONE" | "EMPTY" | "FAILED" | "PURGED";

/** Part of a highlighted text. Plain text: rendered as text, never as HTML. */
export type Segment = { text: string; match: boolean };

export type SearchHit = {
  documentId: number;
  folderId: number;
  title: string;
  /** The title split into matching and non-matching parts */
  titleSegments: Segment[];
  status: DocumentStatus;
  owner: string;
  updatedAt: string;
  versionNumber: number;
  fileName: string;
  mimeType: string;
  textStatus: TextStatus;
  /** Up to three passages of the file's text around the matches */
  snippets: Segment[][];
};

export type SearchResults = {
  query: string;
  /** Exact, and only documents this user may see */
  total: number;
  page: number;
  size: number;
  /** Matches per status, before the status filter (the numbers on the filter chips) */
  statusCounts: Partial<Record<DocumentStatus, number>>;
  /** Changes not searchable yet (still queued for the index) */
  pendingChanges: number;
  hits: SearchHit[];
};

export type DocumentSearchStatus = {
  textStatus: TextStatus;
  characters: number | null;
  truncated: boolean;
  /** Why the text couldn't be read: "unreadable", "missing_file", "gave_up" or "quarantined" */
  failure: string | null;
  indexPending: boolean;
};

/** The tenant's search index, for admins. */
export type SearchIndexStatus = {
  index: string | null;
  documentsInIndex: number;
  documentsInDatabase: number;
  queued: number;
  failing: number;
  texts: Record<TextStatus, number>;
};

export type RebuildResult = { index: string; previousIndex: string | null; documents: number; tookMillis: number };

// ---- signatures (SignatureDtos) -----------------------------------------------------------------------

export type ProblemKind = "missing" | "altered" | "link_broken" | "unknown_key" | "bad_signature";
export type ChainProblem = { seq: number; kind: ProblemKind; message: string };

/** One signed review decision, as stored, with the outcome of checking it. */
export type SignatureView = {
  seq: number;
  documentId: number;
  versionNumber: number;
  versionSha256: string;
  reviewId: number;
  taskId: number;
  step: number;
  decision: "APPROVED" | "REJECTED";
  signer: string;
  signedAt: string;
  commentSha256: string | null;
  previousHash: string;
  hash: string;
  keyId: string;
  signature: string;
  valid: boolean;
  problem: ChainProblem | null;
};

export type ChainReport = {
  intact: boolean;
  entries: number;
  headSeq: number | null;
  headHash: string | null;
  firstProblem: ChainProblem | null;
  checkedAt: string;
};

export type SigningKey = { keyId: string; algorithm: string; publicKeyPem: string; createdAt: string; current: boolean };

// ---- retention and legal hold (RetentionDtos) ---------------------------------------------------------

export type RetentionPolicy = { folderId: number; folderName: string; keepReplacedDays: number; updatedBy: string; updatedAt: string };

export type LegalHold = {
  id: number;
  target: "FOLDER" | "DOCUMENT";
  folderId: number | null;
  documentId: number | null;
  targetName: string;
  reason: string;
  placedBy: string;
  placedAt: string;
  releasedBy: string | null;
  releasedAt: string | null;
  releaseReason: string | null;
};

export type FolderRetention = {
  folderId: number;
  /** The policy set on this folder */
  own: RetentionPolicy | null;
  /** The policy that applies here: its own or the nearest ancestor's */
  effective: RetentionPolicy | null;
  /** Active holds on this folder or above it */
  holds: LegalHold[];
};

export type ScheduledDeletion = { versionNumber: number; replacedAt: string; deleteAfter: string | null };

export type DocumentRetention = {
  documentId: number;
  effective: RetentionPolicy | null;
  holds: LegalHold[];
  scheduled: ScheduledDeletion[];
};

export type RetentionRunResult = { versionsDeleted: number; filesRemoved: number };

// ---- milestone 5: directory, dashboard, virus scans ------------------------------------------------------

/** What a workflow step can name (admins): the company's people, and the groups and roles. */
export type DirectoryOverview = {
  users: { username: string; displayName: string; email: string | null; manager: string | null }[];
  groups: string[];
  roles: string[];
};

export type ScanStatus = "PENDING" | "CLEAN" | "INFECTED";
export type ScanView = { status: ScanStatus; signature: string | null; scannedAt: string | null };

export type ScanSummary = {
  files: Record<ScanStatus, number>;
  quarantined: { documentId: number; title: string; versionNumber: number; sha256: string; signature: string; scannedAt: string }[];
};

export type Dashboard = {
  days: number;
  since: string;
  generatedAt: string;
  totals: { openTasks: number; overdueTasks: number; reviewsInProgress: number; reviewsFinished: number; averageApprovalHours: number | null };
  openTasks: { assignee: string; open: number; overdue: number; oldestAssignedAt: string }[];
  approvers: { assignee: string; decided: number; approved: number; rejected: number; averageHours: number | null; medianHours: number | null }[];
  workflows: {
    key: string; name: string; approved: number; rejected: number; withdrawn: number; inProgress: number;
    averageApprovalHours: number | null; medianApprovalHours: number | null;
  }[];
  weeks: { weekStart: string; approved: number; rejected: number; withdrawn: number }[];
};
