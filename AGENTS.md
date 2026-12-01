# AGENTS.md: guide for coding agents working on this repository

DocFlow: document management with an approval workflow (project 5 of the owner's resume
projects; the plan is in `C:\Projects\resume-projects\resume-projects\REMAINING-PROJECTS.md`).
Teams upload documents into folders with access lists. Each upload becomes an immutable,
content-addressed version, verified by SHA-256 and scanned by ClamAV. Versions go through
configurable review workflows (which admins design by dragging steps into order) before they're
published, and a dashboard shows who has what waiting. The text inside the files is searchable, with permissions applied inside
every query. Every decision is signed into a tamper-evident chain; retention policies delete old
files unless a legal hold says no. Everything is audited, and tenants are isolated down to Postgres
row-level security.

It's an enterprise-style reference project, and the code doubles as learning material (the owner
is learning Java), so keep explanatory comments and idiomatic code. The README is the human-facing
overview; this file is the operating manual. When they disagree, check the code and fix the doc.

## Status: what's built and what's left

**Done: milestone 1, store and version** (2026-11-24):

- **Schema** (Flyway V1..V3):
  - tenants, folders, folder access lists, blobs, documents, uploads, versions, audit events;
  - row-level security on every tenant table and composite `(tenant_id, id)` foreign keys;
  - append-only triggers, gap-free version numbering, and a deferred "a document has a version"
    check;
  - column-level grants;
  - Spring Session tables.
- **Tenancy**:
  - the tenant comes from the token's `tenant_id` claim; `TenantRequestFilter` (the last filter,
    after Spring Security) binds it for the request as a `ScopedValue` (`CurrentTenant`);
  - `TenantTransactionConfig` sets `app.tenant_id` (transaction-local) at every BEGIN;
  - Hibernate `@TenantId`;
  - `TenantGuard` refuses tokens without a known tenant (403).
- **Folders**:
  - a tree with access lists (USER/GROUP/ROLE, VIEW/EDIT/MANAGE), inheritance with walls, and
    effective permissions from one recursive CTE (`FolderAccess`);
  - rename and access-list edits use optimistic locking;
  - lockout protection;
  - "invisible means 404".
- **Uploads**:
  - presigned PUT with the SHA-256 signed in;
  - per-tenant dedup;
  - three-phase complete (claim, verify outside any transaction, accept), plus rejection
    recording, idempotent completion and stale-version checks;
  - an expiry job (`SKIP LOCKED`, per tenant, grace period for VERIFYING).
- **Documents**:
  - a state machine (DRAFT/IN_REVIEW/PUBLISHED/ARCHIVED; M1 uses DRAFT and ARCHIVED);
  - rename, archive and restore;
  - title search filtered by visible folders inside the query;
  - presigned downloads (attachment, original name), audited;
  - history.
- **Web**:
  - a React SPA behind nginx: folder tree, folder page, upload with progress steps,
    permissions editor, document page (versions, downloads, history, actions from
    `allowedActions`), audit trail;
  - BFF sign-in (Keycloak code + PKCE, HttpOnly session, CSRF).
- **Delivery**:
  - Docker Compose (postgres, keycloak, seaweedfs, docs-api, web);
  - `demo.ps1` (the plan's milestone-1 flow) and `smoke-web.ps1`;
  - GitHub Actions CI with Trivy, and Dependabot.

**Done: milestone 2, workflow engine** (2026-11-24):

- **Schema** (V4, V5):
  - `workflow_definitions` and `workflow_steps`: versioned, append-only, consecutive versions per
    key (trigger), approver rules (ROLE / GROUP / USER / OWNER_MANAGER), modes ANY / ALL / QUORUM n,
    an optional deadline and escalation rule per step;
  - `workflow_instances` (one per document version under review, pinned to a definition version;
    at most one in progress per document) and `step_tasks` (one per approver; a trigger lets a task
    be decided exactly once);
  - `notifications` (dedup keys), `event_publication` (Spring Modulith's outbox),
    `documents.published_version_id`;
  - V5 seeds `policy-review` for Acme (legal ANY, then DIRECTOR ALL within 48 h, escalating to
    ADMIN) and `manager-approval` for Globex.
- **Engine** (`workflow.engine`): a pure state machine, no Spring, no I/O. `start`, `activate`,
  `decide`, `delegate`, `escalate`, `withdraw` take the review state and return the new state plus
  `Effect`s. No self-approval: the owner and the submitter never get a task.
- **Around it** (`ReviewService`):
  - every operation locks the review row, runs the engine, resolves approvers for a starting step
    (falling back to the escalation approvers if too few are left), stores the result, publishes or
    sends back the document, audits, and publishes events;
  - submit checks that every step has enough approvers now (422 `not_enough_approvers`);
  - reviewers may read and download the document even without folder permission
    (`ReviewerAccess`, implemented by workflow, declared in documents: no module cycle);
  - escalation job: `FOR UPDATE SKIP LOCKED`, per tenant, one review per transaction; a review that
    can't be escalated is marked and audited instead of blocking the queue.
- **Directory** (`directory`): `UserDirectory` over Keycloak's admin API, through the confidential
  client `docflow-directory` (client credentials, read-only realm-management roles, client scope
  `kc-admin-api`), always filtered to the caller's tenant.
- **Notifications** (`notifications`): emails to Mailpit for new tasks (and delegations and
  escalations) and for outcomes, from the outbox, at most once per dedup key.
- **Web**: a review panel on the document page (submit with a workflow, approve, reject with a
  reason, delegate, withdraw, step timeline, earlier reviews), a "My tasks" inbox with a badge, and
  a read-only workflows page.
- **Delivery**: Mailpit in Compose; `demo.ps1` runs the plan's review flow, the emails and an
  escalation; `scripts/keycloak-add-directory-client.sh` upgrades an existing Keycloak.

**Done: milestone 3, search** (2026-11-24):

- **Schema** (V6): `blob_texts` (the text Tika extracted per stored file, keyed like `blobs`, so
  identical files are read once; status PENDING / DONE / EMPTY / FAILED) and `search_queue` (the
  index's outbox). Triggers fill both in the same transaction as the change: a new blob queues its
  extraction; any insert or update of a document, and a file's text becoming ready, queue the
  document. V6 backfills both for existing data.
- **Extraction** (`TextExtractor`): claims one file at a time (`SKIP LOCKED` + a lease), streams it
  from SeaweedFS to Apache Tika 4.2 (its own container: hostile files are parsed there, in a forked
  JVM), stores the tidied text (at most 1,000,000 characters, then "truncated"). Tika 4xx = FAILED
  "unreadable" at once; Tika unreachable = retried with growing pauses, FAILED "gave_up" after 5.
- **Indexing** (`SearchIndexer`): claim a batch of queued documents (remembering each row's change
  number), read their current state, `_bulk` it to OpenSearch with `refresh=wait_for`, then delete
  each row only if its change number is unchanged (a change made meanwhile stays queued).
- **OpenSearch** (3.10, `infra/opensearch`): a trimmed image (only the security plugin), DocFlow's
  own users instead of the demo ones: `admin`, and `docflow` (role `docflow_app`: indices
  `docflow-docs-*` only), which the API signs in as. One index per tenant behind a read alias
  and a write alias; `action.auto_create_index=false`.
- **Search** (`SearchService`, `SearchQuery`): `GET /api/search?q=&status=&page=&size=`,
  `simple_query_string` over title, file name and text (English stemming, all words must match),
  the tenant and the caller's visible folders in `bool.filter`, the status chip in `post_filter`,
  counts per status, exact totals, highlights returned as plain text segments (private-use marker
  characters, never HTML), and `pendingChanges` (what isn't searchable yet).
- **Rebuild** (`SearchIndexes.rebuild`, `POST /api/search/index/rebuild`, ADMIN, audited): new
  index, move the write alias, copy everything from Postgres with "create only", move the read
  alias, delete the old index; searches keep answering throughout. A missing index is recreated and
  refilled by itself. `scripts/rebuild-search-index.ps1` is the command; `GET /api/search/index`
  shows the index's state.
- **Web**: a search box in the header, a search page (status chips with counts, highlighted titles
  and snippets, paging, "N changes not searchable yet", an index card with Rebuild for admins), and
  the text status on the document page.
- **Delivery**: OpenSearch and Tika in Compose; `demo.ps1` shows search, its permission filter and a
  rebuild; `smoke-web.ps1` searches through nginx with the session.

**Done: milestone 4, signatures and retention** (2026-11-24):

- **Schema** (V7): `signatures` (append-only; a trigger refuses an entry that doesn't continue the
  tenant's chain), `retention_policies` (one per folder), `legal_holds` (folder or document;
  released once, never deleted), `version_purges` and `blob_purges` (what retention deleted),
  `blob_texts` status PURGED (triggers clear the text when the bytes go, and reset it if the same
  content is uploaded again).
- **Signatures** (`signatures` module): `ReviewService.decide` signs every approval and rejection in
  the decision's transaction (`Signatures.sign`): canonical text "DocFlow signed decision v1" with
  the version's SHA-256, decision, signer, time (microseconds) and the previous entry's hash;
  Ed25519; an advisory lock per tenant serialises appends. `GET /api/signatures/verify` (ADMIN,
  AUDITOR) recomputes the chain and names the first broken link (`missing`, `altered`,
  `link_broken`, `unknown_key`, `bad_signature`); `GET /api/signatures/keys` publishes the public
  keys; `GET /api/reviews/{id}/signatures` checks one review's entries.
- **Keys** (`SigningKeys`): a PKCS#12 keystore on the `signing-keys` volume, created on first start
  (password `SIGNING_KEYSTORE_PASSWORD`), newest key signs, older keys still verify. Verification
  never trusts the database for keys. `SelfSignedCertificate` writes the X.509 certificate PKCS#12
  requires (the JDK can't), checked by the JDK's own parser.
- **Certificate** (`ReviewCertificates`, `CertificatePdf`, OpenPDF 3): `GET /api/reviews/{id}/certificate`
  for decided reviews (VIEW on the document or reviewer); generated from the signatures and
  checked as it's made; audited (`CERTIFICATE_ISSUED`).
- **Retention** (`retention` module): per-folder policy "keep replaced versions N days" (nearest one
  up the tree wins; no walls); holds on folders (covering everything below) or documents;
  `RetentionRun` (hourly job, or `POST /api/retention/run` for admins) finds due versions in one
  query, then deletes each in its own transaction after re-checking policy and holds under a shared
  per-tenant lock (placing or releasing a hold takes it exclusively). The current and the published
  version are never deleted.
- **Deleting** (`documents.VersionPurges`): "files go, records stay": a `version_purges` row, the
  audit event `VERSION_FILE_DELETED`, and the bytes only when no other version uses them (a lock per
  stored file guards against an upload reusing them at that moment). Downloads answer 410
  `version_deleted`. An upload of deleted content stores it again (`Blobs.restore`).
- **Web**: signed decisions and a certificate link in each earlier review, "File deleted" in the
  versions table, retention and hold cards on folder and document pages (admins edit), and a
  Compliance page (ADMIN, AUDITOR): verify the chain, the keys, legal holds, "run retention now".
- **Delivery**: the `signing-keys` volume; `demo.ps1` verifies the chain, downloads the
  certificate, shows a tampered entry caught (as the Postgres superuser, then put back), and
  retention held back by a hold, then released.

**Done: milestone 5, polish** (2026-11-24). All of the plan's milestones are built.

- **Schema** (V8): `blob_scans`, one row per stored file (like `blobs`): PENDING / CLEAN / INFECTED,
  the signature, the engine version, attempts and `not_before` for the background job. V8 backfills
  every existing file as PENDING. A trigger drops a file's extracted text when it turns INFECTED
  (`blob_texts` FAILED "quarantined"), which queues its documents for re-indexing.
- **Virus scanning** (`documents.scanning`, internal to `documents`):
  - `ClamAv`: clamd's TCP protocol by hand (`zVERSION`, then `zINSTREAM` with 4-byte big-endian
    chunk lengths, NUL-terminated replies), streaming from SeaweedFS in 64 KB chunks;
  - `UploadService.complete` scans the staged object after the hash check: INFECTED = upload
    REJECTED (422 `virus_found`, the signature in the audit event), ClamAV unreachable = 503 and the
    upload goes back to PENDING (complete it later), CLEAN = accepted with a `blob_scans` row in the
    same transaction. Content that is "already stored" is accepted only if its scan is CLEAN; one
    never scanned (stored before V8) is scanned on the spot;
  - `BackgroundScanJob` (every 30 s): per tenant, up to 50 PENDING files per run (`SKIP LOCKED`,
    10-minute lease), stops for the run when ClamAV is down (retry after a minute); a flagged file
    is quarantined and audited (`FILE_QUARANTINED` per document using it);
  - quarantine: download and submitting for review answer 409 `file_quarantined`; the versions
    table says so and offers no download; `GET /api/scans` (ADMIN, AUDITOR) counts files per status
    and lists the quarantined ones (Compliance page); files whose bytes retention deleted aren't
    counted (nothing left to scan: the job skips them, and an upload of the same content is scanned);
  - search: `BlobTexts.claimNext` only takes files whose scan is CLEAN, so Tika never parses a file
    ClamAV hasn't passed.
- **Dashboard** (`workflow.ReviewDashboard`, `GET /api/dashboard?days=30`, ADMIN and AUDITOR):
  totals, open and overdue tasks per approver, decisions per approver with average and median time
  (assigned to decided), per-workflow outcomes and time from submission to approval, reviews
  finished per week. Plain SQL (`FILTER`, `percentile_cont`), per request, under RLS.
- **Directory overview** (`GET /api/directory`, ADMIN): the tenant's users (Keycloak `q=tenant_id:`
  search, filtered again), groups and roles (without Keycloak's own), for the designer's pickers.
- **Web**:
  - workflow designer (`/workflows/new`, `/workflows/:key/edit`, admins): steps reordered with
    dnd-kit (drag handle with pointer or keyboard: Space, arrows, Space) or the arrow buttons;
    approver pickers with suggestions from the directory, and a warning for a name it doesn't know;
    deadline and escalation; a preview in sentences; publishes with `basedOnVersion`, the version
    the edit started from (kept in state: a refetch of the list never resets or re-bases the editor);
    the server's field errors (`steps[i].field`) shown at their step; screen-reader announcements
    name the step and its position (`lib/designer.ts`, pure and tested). The workflows page gets
    "New workflow", "Edit" and "Earlier versions" (newest first);
  - dashboard page (`/dashboard`, admins and auditors): period selector, totals, tables, a weekly bar
    chart drawn with plain elements and the numbers as text (`lib/dashboard.ts`);
  - scan badges in the versions table ("✓ Scanned", "Not scanned yet", "Quarantined: signature");
    a virus scanning card on the Compliance page.
- **Delivery**: ClamAV 1.5.5 in Compose (`clamav-data` volume, `clamdcheck.sh` health check, the API
  waits for it); `demo.ps1` shows a clean scan, the EICAR test file refused, a workflow version
  with reordered steps and a stale edit refused, the dashboard, and the background scan finished.

Verified state: see "Status of verification" at the end of this file (kept current by whoever
last ran the checks).

**Known gaps in what's built** (fix these before or alongside new features):

- The CI workflow has never run (no remote repository yet).
- Decisions made before milestone 4 aren't signed (history can't honestly be signed afterwards):
  their reviews' certificates list no signed decisions.
- No key rotation command: the keystore supports several keys (the newest signs, all verify), but
  adding one means adding an entry to the keystore by hand (keytool, with the alias as key id).
  Back up the `signing-keys` volume with the database: losing the key doesn't lose any signature,
  but nothing could verify them any more.
- Certificates use the PDF standard fonts: titles in non-Latin scripts would need an embedded font.
- Retention covers replaced versions only. Archived documents aren't disposed of, and nothing is
  ever deleted from the database (by design: records stay).
- Search finds documents by their folder permission only. A reviewer without folder access (who
  may read the document they review) doesn't find it by search; "My tasks" links to it.
- Search covers each document's current version (title, file name, text), not older versions or
  the history. No OCR: images and scans are found by title and file name only.
- Paging stops at 1,000 results (OpenSearch's default result window); `search_after` would lift it.
- The rebuild runs inside the HTTP request (and one database transaction): fine for thousands of
  documents, not for millions (that would want a background job with progress).
- Inside OpenSearch, node-to-node TLS uses the image's demo certificates (one node, nothing to talk
  to), and the API talks plain HTTP to it on the Docker network; the password is still required.
- Files are scanned once. A CLEAN file isn't rescanned when ClamAV's database learns a new
  signature (a periodic rescan would reuse `BackgroundScanJob`). Quarantine blocks downloads and
  reviews; it doesn't delete the bytes (versions and blobs are append-only).
- ClamAV's `StreamMaxLength` is 100 MB by default; the upload limit is 50 MiB. Raise both together,
  or bigger uploads are refused `not_scannable`.
- Files stored before V8 can be downloaded until the background scan reaches them (only INFECTED
  blocks a download). On an upgraded stack that window is the first few minutes.
- The designer publishes; there are no saved drafts, no way to retire a workflow, and the
  approver fields are free text with suggestions. The server doesn't check that a group, role or
  user exists when a workflow is published (only the format); the designer warns, and submitting a
  document fails with 422 `not_enough_approvers` until it exists.
- The dashboard is computed per request (no caching, no history of its own): fine for thousands of
  reviews. Times are wall-clock hours (weekends count).
- Only one realm user has role DIRECTOR (dora), so an ALL step over DIRECTOR has one approver in the
  demo; tests add a second director (victor) in `TestDirectory`.
- No reminder emails before a deadline, and no per-folder default workflow (the submitter picks one).
- The "My tasks" badge refreshes every 30 seconds (polling), not live.
- Browser check done once by an agent (signed in as alice): home page, folder page, document page,
  permissions editor (a save, audited), audit trail, and the browser's download (redirect to the
  signed URL, matching SHA-256, attachment + sandbox CSP) and upload paths through nginx. Not
  clicked by hand yet: the file picker of the upload form itself, rename, archive/restore buttons
  (component tests cover them).
- USER and GROUP principals in access lists are free text: there is no lookup against Keycloak, so
  a typo grants nothing (and fails silently). A Keycloak admin-API lookup (or a cached directory) is
  the fix.
- No folder moves, no folder or document deletion (retention deletes replaced versions' files only).
- A staged object whose delete failed stays in `{tenant}/staging/` (logged; harmless). A periodic
  sweep of staging keys older than the URL lifetime would remove them.
- Downloads are audited when the link is issued, not when the bytes are transferred (the store's
  access log would be the proof of transfer).

**What's left**: nothing from the plan. The exercises in the learning guide and the known gaps above
are the natural next steps.

Ops follow-ups: push to a remote and get CI green; a Playwright browser test of upload and download
through nginx; make `smoke-web.ps1` work in PowerShell 7 and add it to CI.

## Map

| Path | What |
|---|---|
| `services/docs-api/` | The API: Java 25, Spring Boot 4.2, Spring Security 7 (JWT resource server + OAuth2 login as BFF), Spring Session JDBC, Hibernate 7, Flyway, Spring Modulith 2.2, AWS SDK v2 (S3 client + presigner), springdoc |
| `services/docs-api/src/main/resources/db/migration/` | V1 schema (RLS, triggers, grants), V2 browser sessions, V3 tenants, V4 review workflows + outbox + notifications, V5 demo workflow definitions, V6 search (extracted texts, the index's queue, their triggers), V7 signatures, retention policies, legal holds, deletion records, V8 virus scans (and the trigger dropping a quarantined file's text) |
| `services/docs-api/src/main/resources/search/document-index.json` | The index's settings and mapping (analyzer, fields). Changed it? Run `rebuild-search-index.ps1` |
| `web/` | React 19, TypeScript 6, Vite 8, Tailwind 4, TanStack Query, React Router; served by nginx (`nginx.conf`: proxy for the API **and** for presigned storage URLs, CSP). No OIDC library, no tokens |
| `infra/keycloak/docflow-realm.json` | Realm `docflow`: roles ADMIN/AUDITOR/DIRECTOR, groups legal/finance/directors, user attributes `tenant_id` and `manager` (admin-edit only), clients `docflow-web` (confidential, code + PKCE), `docflow-directory` (service account for the user directory) and dev-only `docflow-cli`, 8 demo users in 2 tenants. Generated by `make_realm.py` (edit that, then rerun it) |
| `infra/opensearch/` | OpenSearch image: `Dockerfile` (only the security plugin), `docflow-entrypoint.sh` (writes users `admin` and `docflow` with hashed passwords from `.env`), `security/roles.yml` (`docflow_app`: `docflow-docs-*` only) and `roles_mapping.yml`. The tests build the same image |
| `services/docs-api/Dockerfile` | Build and runtime image; creates `/var/lib/docflow/signing` (mode 700, the app user) for the keystore volume |
| `infra/postgres/init/01-init.sh` | Logins `docflow_owner` (owns schema, runs Flyway), `docflow_app` (the API, NOBYPASSRLS), `keycloak` |
| `docker-compose.yml` | postgres, keycloak, seaweedfs, mailpit, opensearch, tika, clamav, docs-api, web (compose project `document-workflow`); volumes include `signing-keys` (back it up with the database) and `clamav-data` (the virus database) |
| `scripts/` | `init-env.ps1`, `lib.ps1` (API helpers, uploads, a PDF generator, review tasks, search, downloads, `Invoke-Psql` for the tamper demo), `demo.ps1` (`-SkipEscalation` saves 1.5 min; the EICAR test file exists only in memory there), `smoke-web.ps1`, `get-token.ps1`, `rebuild-search-index.ps1` (the index rebuild command), `keycloak-add-directory-client.sh` (upgrade an existing Keycloak, Git Bash) |
| `.github/` | CI (`mvnw verify`, web lint/test/build, Trivy, compose + demo) and Dependabot |

Modules are the direct sub-packages of `com.docflow` (`ModularityTests` fails the build on a cycle
or on use of another module's internals):

```
shared     (OPEN) errors, Actor, TokenClaims, security, CurrentTenant + TenantRequestFilter,
           the RLS transaction manager, Tenants, TenantGuard
audit      AuditTrail (append-only events), GET /api/audit           -> shared
storage    BlobStorage: presign PUT/GET, size, sha256, copy, delete   -> shared
folders    Folder, access lists, FolderAccess (permissions)           -> audit
documents  Document, DocumentVersion, Upload, UploadService,
           DocumentService, UploadCleanupJob, ReviewerAccess (port);
           scanning/ (internal): ClamAv, VirusScans, BackgroundScanJob -> folders, storage, audit
directory  UserDirectory: groups, roles, managers, emails, overview   -> shared
workflow   definitions, ReviewService, ReviewEscalationJob, events,
           ReviewDashboard; engine/ (pure, internal): ReviewEngine,
           Model, Effect                                              -> documents, folders, directory, audit
notifications  ReviewNotifications (emails from the outbox)           -> workflow (events), directory
search     TextExtractor + Tika, SearchIndexer + SearchQueue,
           SearchIndexes (create, rebuild), SearchService, SearchQuery -> documents, folders, storage, audit
signatures SigningKeys (keystore), Signatures (sign, verify), SignedEntry -> shared
retention  RetentionPolicies, LegalHolds, RetentionRun + RetentionJob -> documents, folders, audit
```

`documents` also holds `VersionPurges` (deleting files; retention decides what and when) and
`DocumentSnapshots`. `workflow` signs through `signatures` and draws certificates
(`ReviewCertificates`, `CertificatePdf`). Nothing depends on `search`, `retention` or
`notifications`.

## Run it on a new machine

| What | Version | Needed for |
|---|---|---|
| Windows 10/11 | | the helper scripts are PowerShell 5.1 |
| Docker Desktop | 4.x, Compose v2, WSL 2 (tested with Engine 29.9) | everything, including the Java build and tests |
| Node.js | 24 (npm 11), **optional** | `npm run dev` or running web tests without Docker |
| JDK / Maven | **not needed** | Java builds and tests run in `eclipse-temurin:25-jdk` |

Give Docker about 8 GB of memory (the stack uses about 3.5 GB, ClamAV's virus database about 1 GB of
it; the backend tests start their own Postgres, SeaweedFS, OpenSearch and Tika, about 3 GB more,
and a fake clamd).
Free ports on 127.0.0.1: **5980** (web), **8980** (API), **8981** (Keycloak), **58432** (Postgres;
the plan said 55432, but another local project holds it), **59000** (SeaweedFS S3), **51026** and
**58026** (Mailpit SMTP and UI), **59200** (OpenSearch), **59998** (Tika), **53310** (ClamAV).

```powershell
cd C:\Projects\document-workflow
.\scripts\init-env.ps1                 # creates .env with random secrets (never copy .env.example by hand)
docker compose up -d --build --wait    # first time 5-10 min
docker compose ps                      # postgres, keycloak, seaweedfs, mailpit, opensearch, tika, clamav, docs-api, web: all "healthy"
.\scripts\demo.ps1
.\scripts\smoke-web.ps1
```

| URL | What | Sign in with |
|---|---|---|
| http://localhost:5980 | the web app | `alice`, `fred`, `liam`, `lena`, `dora`, `audrey`, `gary`, `gwen`; password = `DEMO_USER_PASSWORD` in `.env` |
| http://localhost:8980/swagger-ui.html | the API | "Authorize" with `.\scripts\get-token.ps1 fred` |
| http://localhost:8981 | Keycloak admin | `admin` / `KEYCLOAK_ADMIN_PASSWORD` |
| 127.0.0.1:58432 | Postgres (db `docflow`, schema `docflow`) | `docflow_app` (RLS applies: `SELECT set_config('app.tenant_id','acme',false)` first) or `postgres` |
| 127.0.0.1:59000 | SeaweedFS S3 (signed requests only) | `STORAGE_ACCESS_KEY` / `STORAGE_SECRET_KEY` |
| http://localhost:58026 | Mailpit: every email the app sent | (no sign-in) |
| http://localhost:59200 | OpenSearch (e.g. `/_cat/indices?v`, `/docflow-docs-acme/_search`) | `admin` / `OPENSEARCH_ADMIN_PASSWORD`, or `docflow` / `OPENSEARCH_APP_PASSWORD` |
| http://localhost:59998/tika | Tika (PUT a file, get its text) | (no sign-in; only the API uses it) |
| 127.0.0.1:53310 | ClamAV's clamd (TCP: `zPING`, `zVERSION`, `zINSTREAM`) | (no sign-in; only the API uses it) |

**Upgrading a stack created before milestone 5** (keeps its data): `docker compose up -d --build
--wait` (no new secret). ClamAV starts first (loading its database takes a minute or two); Flyway
applies V8, which marks every stored file PENDING, and the background job scans them all within a
few minutes (`GET /api/scans`, or the Compliance page).

**Upgrading a stack created before milestone 2** (keeps its data): `.\scripts\init-env.ps1` (adds
`KEYCLOAK_DIRECTORY_SECRET` to `.env`), then in Git Bash `./scripts/keycloak-add-directory-client.sh`
(adds the directory client to the running Keycloak, which won't re-import its realm), then
`docker compose up -d --build --wait` (Flyway applies V4 and V5).

**Upgrading a stack created before milestone 4** (keeps its data): `.\scripts\init-env.ps1` (adds
`SIGNING_KEYSTORE_PASSWORD`), then `docker compose up -d --build --wait`. Flyway applies V7; the API
creates the keystore on the new `signing-keys` volume and signs decisions from then on.

**Upgrading a stack created before milestone 3** (keeps its data): `.\scripts\init-env.ps1` (adds
`OPENSEARCH_ADMIN_PASSWORD` and `OPENSEARCH_APP_PASSWORD`), then `docker compose up -d --build
--wait`. Flyway applies V6, which queues every existing file for extraction and every document for
the index; the API creates each tenant's index at startup and the workers fill it within a minute.

- `docker compose down -v` deletes everything, including the Keycloak realm (re-imported on the
  next start) and all stored files.
- Passwords in `.env` are baked into the Postgres, Keycloak, OpenSearch and signing-keys volumes at
  their first start: if you regenerate `.env`, also run `down -v`.
- Hot reload for the web app: `docker compose stop web`, then `cd web; npm install; npm run dev`.
  Vite on 5980 proxies `/api` to 8980 and `/docflow-blobs` to 59000 with the Host header unchanged.

## Run and verify

| Check before you call a change done | Command (from the repo root) |
|---|---|
| Backend: Checkstyle, `javac -Werror`, all tests (Testcontainers: Postgres, SeaweedFS, OpenSearch, Tika; a fake clamd; about 10 min) | `docker run --rm -v "${PWD}:/workspace" -v document-workflow-m2:/root/.m2 -v /var/run/docker.sock:/var/run/docker.sock -e TESTCONTAINERS_HOST_OVERRIDE=host.docker.internal -w /workspace/services/docs-api eclipse-temurin:25-jdk sh mvnw -B verify` (the whole repository is mounted: the tests build `infra/opensearch`) |
| Web | In `web/`: `npm run lint`, `npm test`, `npm run build` (includes `tsc`) |
| Running stack | `docker compose up -d --build docs-api web`, then `.\scripts\demo.ps1` and `.\scripts\smoke-web.ps1`; UI changes: also sign in at http://localhost:5980 |

From Git Bash, prefix the docker command with `MSYS_NO_PATHCONV=1` and use `//var/run/docker.sock`.

## Invariants: do not break these

**Tenancy**
- The tenant comes only from the verified token's `tenant_id` claim (`TokenClaims`, `Actor`),
  never from a request parameter or body. `TenantRequestFilter` binds it after Spring Security
  has authenticated the request; jobs bind it with `CurrentTenant.runAs/callAs`.
- `CurrentTenant` (and so Hibernate's tenant resolver and the transaction manager) must never read
  `SecurityContextHolder`: loading a browser's security context loads its Spring Session row in a
  transaction, and starting that transaction asked for the tenant again, an endless recursion
  (`StackOverflowError`, see "Things that already bit us").
- All data access runs inside a transaction (services are `@Transactional`; jobs use
  `TransactionTemplate` inside `CurrentTenant.runAs/callAs`). Outside one, or without a tenant,
  row-level security returns nothing. That is the intended failure mode; don't "fix" it with a
  BYPASSRLS login.
- `set_config('app.tenant_id', ?, true)`: the `true` (transaction-local) is what keeps a pooled
  connection from carrying a tenant into the next request. Never use `false` or `SET`.
- Every new tenant table: a `tenant_id` column, `UNIQUE (tenant_id, id)`, composite foreign keys,
  `ENABLE ROW LEVEL SECURITY` + the `tenant_isolation` policy, `@TenantId` on the entity, and
  `tenant_id = :tenant` in plain SQL anyway (clarity and index use).
- Deduplication of blobs is per tenant (`{tenant}/blobs/{sha256}`). Never share blobs across tenants.

**Permissions**
- Only `FolderAccess` computes permissions. Invisible = 404 (`NotFoundException`), visible but not
  enough = 403 `missing_permission`. Re-check permissions at upload completion, not only at start.
- The UI renders `allowedActions` / `canUploadVersion` / `permission` from the API. `canDo` in the
  web app only decides which buttons to show; don't re-implement rules in TypeScript.

**Files and versions**
- File bytes never pass through the API: uploads PUT to a presigned URL, downloads redirect to one.
  The API reads a file only once, to recompute its SHA-256 in `UploadService.complete`.
- Presigned PUTs must sign `x-amz-checksum-sha256`, and the API must still recompute the hash
  before accepting. Keep both checks.
- Presigned URLs are signed for `docflow.storage.public-endpoint` (nginx). nginx must forward
  `/docflow-blobs/` with `proxy_set_header Host $http_host` (with the port); `$host` drops it and
  every signature fails. Keep `Content-Security-Policy: sandbox`, `nosniff`, `limit_except`
  and `Cookie ""` on that location, and never allow HTML/SVG/script types in
  `docflow.uploads.allowed-types`.
- `complete` = three short transactions around the storage work (claim, verify with no
  transaction, accept). Don't merge them: holding a row lock while reading a 50 MB file blocks
  every other upload to the document. A rejection is committed in its own transaction before the
  error is returned.
- Versions, blobs and audit events are append-only (triggers + grants + `@Immutable`). A "change"
  is a new version. Versions are numbered `max + 1` (trigger), and adding one locks the document row
  (`findForUpdate`).

**Review workflows**
- The rules live only in `workflow.engine` (pure: no Spring, no I/O, no clock of its own). Services
  map entities to `Model` records, call the engine, and carry out its `Effect`s. A new rule is an
  engine change with a `ReviewEngineTests` test first.
- Every review operation locks the review row first (`WorkflowInstanceRepository.findForUpdate`),
  then reads its tasks. Lock order: review, then document (only when the review ends). Find a task's
  review by id only (`instanceOfTaskAssignedTo`), never by loading the task entity before the lock.
- A review is pinned to the definition version it started with. Definitions are immutable: a change
  is a new version (`basedOnVersion`, advisory lock per key).
- Nobody approves their own document: the owner and the submitter are excluded when a step starts
  and as delegates. Rejections need a comment.
- Store changed tasks before inserting new ones (`storeTasks`): a person's expired task must be
  closed before their escalation task exists (one open task per person and step, unique index).
- Directory answers are filtered to the caller's tenant; a directory failure is a 503, never "nobody".
- Event listeners bind the event's tenant before opening a transaction (`CurrentTenant.runAs` +
  `TransactionTemplate`): `@ApplicationModuleListener` would start the transaction first, without a
  tenant, and row-level security would hide everything. Listeners are idempotent (dedup keys).

**Search**
- Permissions are never stored in the index. Every search puts the tenant and the caller's visible
  folders (`FolderAccess.visibleFolders`) in `bool.filter`, inside the query; never filter results
  afterwards (the counts and the paging would leak and be wrong). The UI's status chip goes in
  `post_filter`, the permission filter never does.
- The index is derived data: everything in it can be rebuilt from Postgres. Nothing reads it to make
  a decision, and nothing but the indexer and the rebuild writes it.
- Documents are queued by triggers only (`documents`, `blobs`, `blob_texts`), never by hand from
  service code. The indexer indexes the CURRENT state and deletes a queue row only if its change
  number is unchanged. Keep both rules, or changes made during indexing get lost.
- No transaction (or lock) is open while talking to Tika or OpenSearch: claim, work, finish.
- Highlights travel as segments split at U+E000/U+E001; those characters are removed from
  everything indexed. Never switch to HTML tags (`<em>`): the text comes from uploaded files.
- The API signs in to OpenSearch as `docflow`, whose role covers `docflow-docs-*` only. A new kind
  of index must use that prefix (or the role needs changing in `infra/opensearch/security`).

**Signatures**
- A decision is signed in its own transaction, after the effects are carried out (so the chain's
  lock is held only until commit), never later and never by a background job.
- The canonical form ("v1") never changes. A new field means a "v2" form, and verification keeps
  understanding v1. Timestamps are truncated to microseconds before signing (Postgres keeps no more).
- Keys come only from the keystore. Never store a key, or trust one, from the database.
- `signatures` is append-only (triggers, grants); tests that tamper switch triggers off as the
  superuser and must put everything back.

**Retention**
- Nothing in the database is deleted: retention writes `version_purges` and `blob_purges` and removes
  bytes from object storage. The current and the published version are never deleted.
- Every deletion re-checks policy and holds inside its own transaction under the shared hold lock;
  placing or releasing a hold takes it exclusively. Don't delete from a list made earlier without
  that re-check.
- Bytes go only when no unpurged version uses them, decided under `Blobs.lock`; `UploadService.accept`
  takes the same lock. Removing bytes happens in a later transaction that holds the `blob_purges` row.

**Virus scanning**
- Fail closed: no version is recorded unless its file's scan is CLEAN, checked in `complete` (after
  the hash check, before the copy). ClamAV unreachable is a 503 with the upload released, never
  "accept now, scan later".
- Scan results are per stored file (`blob_scans`, like `blobs`). Every `blobs` insert in the upload
  path comes with a CLEAN row in the same transaction; content already stored is reused only if its
  scan is CLEAN (a PENDING one is scanned first).
- A quarantined file is never served (`DocumentService.download`) or put under review
  (`lockForSubmission`), and never sent to Tika (`BlobTexts.claimNext` takes CLEAN files only).
- Nothing about EICAR on disk: the test file is built in memory from base64 (`FakeClamd.eicar()`,
  `demo.ps1`). Windows antivirus quarantines any file containing it, source files included.

**State machines and concurrency**
- Transitions only in `DocumentStatus.after`, `UploadStatus.canMoveTo` and the review engine, as
  exhaustive switches without `default`. The `*StatusTests` and `ReviewEngineTests` hold the rules.
- Edits carry the version the client saw: 409 `stale_version` if it differs, and `@Version` catches
  true races (409 `concurrent_update`).
- Status codes: 404 not found or not visible (also someone else's task), 403 role or permission,
  409 state or concurrency (`invalid_transition`, `stale_version`, `upload_*`, `file_not_uploaded`,
  `task_not_pending`, `already_approver`), 422 business rule (`unsupported_type`, `too_large`,
  `checksum_mismatch`, `size_mismatch`, `would_lock_you_out`, `comment_required`, `self_approval`,
  `not_enough_approvers`, `unknown_user`, `query_too_long`, `invalid_page_size`, `page_out_of_range`,
  `virus_found`, `not_scannable`, `invalid_period`), 409 `rebuild_running`, `review_in_progress`,
  `hold_released`, `file_deleted`, `file_quarantined`, 410 `version_deleted`, 422 `invalid_target`,
  503 `dependency_unavailable` (Keycloak's admin API, OpenSearch, ClamAV).

**Security (BFF)**: as in mini-erp:
- two filter chains (bearer and browser);
- no tokens in the browser;
- cookies `DOCFLOW_SESSION` and `DOCFLOW-XSRF-TOKEN`;
- `/api/**` without a session is 401, never a redirect;
- CSRF on every browser POST/PUT;
- sign-out returns Keycloak's logout URL as JSON;
- secrets only in `.env`, with `${VAR:?}` in Compose.

**Schema**: migrations are immutable once applied (add `V9__...`; V1, V5 and V8 were edited only
before their first real use). `ddl-auto: validate`.

## Conventions

- Constructor injection; records for DTOs and config (`DocflowProperties`); services
  `@Transactional(readOnly = true)` by default; thin controllers; RFC 9457 errors (`Errors`,
  `GlobalExceptionHandler`).
- JPA for aggregates (folders, documents, versions, uploads); `JdbcClient` for set-based or
  recursive SQL (permissions, listings, audit, blobs, the cleanup job). Pass timestamps as
  `OffsetDateTime` in UTC (pgjdbc can't bind `Instant`).
- Spring Boot 4 specifics: `spring-boot-starter-webmvc`, test annotations in new packages,
  Jackson 3 (`tools.jackson.*`, `JsonNode.asString()`, `properties()`, `valueStream()`),
  Testcontainers 2 (`org.testcontainers.postgresql.PostgreSQLContainer`).
- Tests: plain JUnit for pure logic (`ReviewEngineTests`); `IntegrationTest` for everything else:
  - real Postgres, SeaweedFS, OpenSearch (built from `infra/opensearch`, signed in as `docflow`) and
    Tika, MockMvc with signed test tokens, `TestDirectory` (the realm's people plus victor and a
    "board" group) and `RecordingMailSender` in place of Keycloak and SMTP;
  - helpers `folderFor`, `setAcl`, `createDocument`, `upload`, `putFile`, `complete`, `race`,
    `reviewableDocument`, `submitReview`, `taskOn`, `decide`, `eventually` (async notifications);
  - `superuser()` for assertions across tenants, `asApp(tenant, ...)` to run SQL as the app's
    login under RLS.
  - Search tests extend `SearchTest`: `indexNow()` runs extraction and indexing until nothing is
    left (the jobs don't run by themselves in tests), `textDocument`, `createFile`, `search`,
    `matches`, `openSearchAdmin()`; `SampleFiles` builds real PDF, DOCX and PNG files in code.
  - Each test creates its own folders (random names) and file contents (random bytes).
  - `FakeClamd` (a bean in `TestcontainersConfiguration`) speaks clamd's protocol on a random port
    and flags `FakeClamd.eicar()`; `clamd.goDown()` makes it refuse connections (`IntegrationTest`
    brings it back after each test).
  - Retention tests move `MutableClock` forward and run `POST /api/retention/run`; they assert on
    their own documents, not on run totals (other tests' documents share the tenant).
- Web: all HTTP through `apiFetch` and the hooks in `api/hooks.ts`; uploads through
  `lib/upload.ts`; named exports, strict TypeScript, Tailwind, Vitest + Testing Library. Rules
  worth testing live in pure `lib/*.ts` files (`designer.ts`, `dashboard.ts`), pages stay thin.
- The CSP has `style-src 'self'`: no `<style>` elements or `style="..."` in HTML. React's `style`
  prop is fine (React sets it through the CSSOM, which CSP doesn't block); dnd-kit's transforms
  and the dashboard's bar widths rely on that.

## Things that already bit us

- **The tenant lookup that recursed forever** (found only on the real stack, by `smoke-web.ps1`):
  `CurrentTenant` used to read the tenant lazily from `SecurityContextHolder`. For a browser
  request with a session cookie, Spring Security resolves the context by loading the Spring Session
  row in a transaction. The transaction manager created an EntityManager, Hibernate asked the tenant
  resolver, which asked `SecurityContextHolder`, which loaded the session again, and so on until a
  `StackOverflowError` (500 on sign-in). MockMvc's `oidcLogin()` never loads a session from the
  database, so the tests missed it. The fix: bind the tenant explicitly in `TenantRequestFilter`.
  `BrowserSessionTests.aRealSessionCookieIsLoadedFromTheDatabase` sends a real session cookie back
  (and fails with the old code).
- Under MockMvc there is no embedded server, so Spring Session ignores
  `server.servlet.session.cookie.*` and names its cookie `SESSION`; the real server uses
  `DOCFLOW_SESSION` (HttpOnly, SameSite=Lax), which `smoke-web.ps1` checks.

- **Keycloak 26.4+ admin API audience.** A token from a realm's own client is refused by the admin
  REST API (401, "Expected audience not available in the token", visible only with debug logging)
  unless its audience is the admin API. The realm's built-in client scope `kc-admin-api` adds it;
  `docflow-directory` has it as a default scope. Listing a role's members also needs `view-realm`.
- In a `UNION ALL`, a bare `NULL` in the first branch is typed text (V5 casts them).
- `Set.of(a, b)` throws when `a` equals `b` (an author who submits their own document): use
  `Set.copyOf(List.of(a, b))`.
- `JdbcClient` refuses a `ResultSetExtractor` that returns null ("No result from
  ResultSetExtractor"); for a statement run for its side effect, use a `RowCallbackHandler`.
- Generic varargs helpers in tests (`Map<String, Object>... steps`) trip `-Werror`; take a `List`.
- **OpenPDF 3** moved from `com.lowagie` to `org.openpdf`; its `brotli4j` dependency drags native
  libraries for ten platforms and is excluded (not needed to write PDFs).
- `assertThatThrownBy(...).hasMessageContaining` sees Spring's wrapper ("bad SQL grammar"), not
  Postgres's text: use `hasStackTraceContaining("permission denied")`.
- Superuser tampering in tests runs in one `DO` block with `set_config('session_replication_role',
  'replica', true)`: `superuser()` opens a new connection per statement, so a separate `SET` would
  be lost.
- **Spring Modulith "Moments" switched scheduling on for everyone.** It comes with the Modulith
  starter and its auto-configuration carries `@EnableScheduling` (unless its time machine is on),
  so since milestone 1 every `@Scheduled` job also ran during the tests, whatever
  `docflow.scheduling.enabled` said. Found when the real indexer claimed documents in the middle of
  a search test (a row leased by thread `pool-4-thread-1`). `pom.xml` now excludes
  `spring-modulith-moments`, and `SchedulingTests` fails if anything turns scheduling on again.
- **Tika 4's `/tika` answers text/plain with Markdown escapes** (`word\_x`, `\<b\>`); `/tika/text`
  gives the plain text. `/rmeta/text` works too, but as JSON with `tk:` keys (Tika 4 renamed the
  `X-TIKA:` metadata) and ignores `writeLimit`.
- **A content type without a charset**: Spring's `StringHttpMessageConverter` encodes a String body
  as ISO-8859-1 unless the content type names a charset, so `application/x-ndjson` turned "é" into
  invalid UTF-8 and OpenSearch refused the document ("failed to parse field [title]"). `OpenSearch`
  sends `application/x-ndjson;charset=UTF-8`; `accentsAndNonLatinTextSurviveTheTripToTheIndex`
  keeps it so.
- **OpenSearch's demo security setup.** The official image's security plugin ships demo users
  with public passwords (`readall`, `kibanaserver`, ...). `infra/opensearch` writes its own
  `internal_users.yml` (only `admin` and `docflow`, BCrypt hashes made at start-up with
  `hash.sh -env`) before the image's entrypoint runs; the security index is created from it on the
  first start only. `plugins.security.ssl.http.enabled=false` as an environment variable overrides
  the demo installer's HTTPS (command-line settings win over `opensearch.yml`).
- `GET /_alias/{name}` needs permission on every index (403 for `docflow`); ask
  `GET /{alias}/_alias` instead.
- Testcontainers builds images with Docker's classic builder: `COPY --chmod` (BuildKit only) fails
  with "Could not build image". Use `RUN chmod`.
- Jackson 3: `JsonNode.deepCopy()` returns `JsonNode`; keep a field typed `ObjectNode` to get one back.
- jsdom computes a link's accessible name from trimmed child elements, so
  `<span>Travel </span><mark>policy</mark>` is named "Travelpolicy"; `Highlighted` renders the
  non-matching parts as bare text nodes.
- `PostgreSQLContainer` is a `GenericContainer`: a second container bean typed `GenericContainer<?>`
  makes injection ambiguous. SeaweedFS has its own `SeaweedFsContainer` class.
- When Flyway creates the schema (tests), the app login needs `GRANT USAGE ON SCHEMA` from a
  migration; in Compose the init script grants it. Without it every query fails with "relation
  does not exist".
- AssertJ's `assertThat(genericHelper(...))` can be ambiguous (Predicate vs IntPredicate); give the
  helper a concrete return type (`countAs` in `TenancyTests`).
- MinIO's free edition is unmaintained (no images since October 2025, repository archived in 2026).
  That's why this project uses SeaweedFS: pinned `chrislusf/seaweedfs:4.53`, credentials from
  `AWS_ACCESS_KEY_ID`/`AWS_SECRET_ACCESS_KEY` (used only when no S3 config file exists), and
  `/healthz` on the S3 port.
- Recent AWS SDKs add CRC checksums to every request by default; `StorageConfig` sets
  `WHEN_REQUIRED` so non-AWS stores aren't confused.
- Windows PowerShell 5.1 sends `Expect: 100-continue` before request bodies; `lib.ps1` turns it off.
- Keycloak 26's user profile drops unknown attributes unless the realm allows them:
  `unmanagedAttributePolicy: ADMIN_EDIT` (users can't change their own `tenant_id`).
- **EICAR and Windows Defender.** The antivirus test string, written literally into any file on a
  Windows machine (a test, a script, a log), gets that file quarantined. Keep it base64 and decode
  it in memory.
- **The quarantined test file leaked into a search test.** Before Tika only got CLEAN files, the
  EICAR file from `VirusScanTests` was queued for text extraction; sending it to Tika through
  Docker's port forwarding failed (`IOException`), so it was retried with growing pauses, and
  `SearchOutageTests` (which moves the clock forward hours at a time) found someone else's file
  given up on. The real fix was the product rule (no Tika for unscanned or quarantined files), not
  the test.
- `JdbcClient`/pgjdbc can't convert Postgres `numeric` (what `avg` and `percentile_cont ... / 3600`
  return) with `getObject(column, Double.class)`; use `getDouble` and `wasNull` (`ReviewDashboard.hours`).
- **TanStack Query drops `mutate(vars, { onSuccess })` when the component unmounts.** The designer
  was keyed by the workflow's version; saving refetched the list, the new version re-keyed (so
  remounted) the editor, and its "go back to the list" never ran. Key components by identity, not
  by data their own mutation changes, and keep "based on" versions in state.
- Keycloak's user search `q=tenant_id:acme` is sent URI-encoded (`q=tenant_id%3Aacme`);
  MockRestServiceServer compares the encoded form.
- Everything mini-erp's AGENTS.md lists about Keycloak (realm import only on first start, kcadm via
  Git Bash with `MSYS_NO_PATHCONV=1`, Secure cookies in `smoke-web.ps1`) applies here too.

## Definition of done

1. `mvnw -B verify` passes (Checkstyle, -Werror, all tests); for web changes, `npm run lint`,
   `npm test` and `npm run build` pass.
2. Schema changes: a new Flyway migration with grants, RLS policy and composite keys for tenant tables.
3. The stack is rebuilt and `.\scripts\demo.ps1` passes; auth or BFF changes: `smoke-web.ps1` too.
4. README and this file updated (status, commands, ports, decisions).
5. Don't commit or push unless the owner asks.

## Learning guide

Read in this order; the tests named show each rule enforced.

1. **Big picture.** `README.md`, `DocflowApplication.java`, `ModularityTests.java`.
2. **Multi-tenancy in three layers.** `V1__schema.sql` (policies, composite FKs),
   `TenantTransactionConfig.java` (`set_config` at BEGIN), `TenantRequestFilter.java` and
   `CurrentTenant.java` (a Java 25 `ScopedValue`, bound per request or per job),
   `TenantIdentifierResolver.java`, `TenantGuard.java`, `TenancyTests.java`.
3. **Permissions from access lists.** `Permission.java`, `FolderAccess.java` (the recursive CTE:
   climb while inheriting), `FolderService.replaceAcl` (optimistic locking, lockout check, audit),
   `FolderAccessTests.java`, `AccessListTests.java`.
4. **Presigned uploads and content addressing.** `BlobStorage.java`, `StorageConfig.java`,
   `UploadService.java` (start; complete in three phases), `Upload.java`, `UploadStatus.java`,
   `web/src/lib/upload.ts`, `web/nginx.conf`, `UploadFlowTests.java`.
5. **Immutability enforced by the database.** `V1__schema.sql` (`forbid_change`,
   `check_version_number`, the deferred `documents_have_a_version`), `DocumentVersion.java`
   (`@Immutable`), `ImmutabilityTests.java`.
6. **State machines.** `DocumentStatus.java`, `DocumentAction.java`, `DocumentStatusTests.java`.
7. **Concurrency.** `DocumentRepository.findForUpdate`, `UploadService.accept`,
   `VersionConcurrencyTests.java`; `UploadCleanupJob` (`FOR UPDATE SKIP LOCKED`), `UploadCleanupTests.java`.
8. **Audit trail.** `AuditTrail.java` (`Propagation.MANDATORY`), `AuditController.java`.
9. **A pure workflow engine.** `workflow/engine/Model.java`, `Effect.java`, `ReviewEngine.java` (every
   rule as a function of state), `ReviewEngineTests.java` (no Spring at all).
10. **Running the engine.** `ReviewService.java` (lock, load, run, drive the effects, store),
    `WorkflowDefinitions.java` (versioned definitions, an advisory lock), `ApproverResolver.java`,
    `WorkflowInstance.java`, `StepTask.java`, `V4__review_workflows.sql`, `ReviewFlowTests.java`,
    `ReviewRulesTests.java`, `ReviewConcurrencyTests.java`, `EscalationTests.java`.
11. **The outbox and notifications.** `ReviewEvents.java`, `ReviewNotifications.java` (bind the tenant,
    dedup, send), `EventPublicationMaintenance.java`, `NotificationTests.java`.
12. **An external directory.** `UserDirectory.java`, `KeycloakDirectory.java` (client credentials,
    token cache, tenant filter), `KeycloakDirectoryTests.java` (a fake Keycloak with
    MockRestServiceServer), `ReviewerAccess.java` (dependency inversion between modules).
13. **Search that respects permissions.** `DocumentService.search` (SQL: the filter is inside the
    query), `SearchTests.java`; then `search/SearchQuery.java` (the same rule in OpenSearch's query
    language), `SearchService.java`, `SearchPermissionTests.java`, `SearchQueryTests.java`.
14. **Text extraction and a search index fed by an outbox.** `V6__search.sql` (the triggers),
    `TextExtractor.java` + `Tika.java` + `BlobTexts.java` (claim, work outside a transaction,
    finish), `SearchQueue.java` (the change-number rule), `SearchIndexer.java`, `OpenSearch.java`
    (aliases, bulk), `SearchIndexes.java` (rebuild without downtime), `infra/opensearch/` (least
    privilege), `SearchIndexingTests.java`, `SearchRebuildTests.java`, `SearchOutageTests.java`,
    `web/src/pages/SearchPage.tsx`, `web/src/components/Highlighted.tsx`.
15. **Signatures and a tamper-evident chain.** `signatures/SignedEntry.java` (the canonical form),
    `Signatures.java` (append under a lock; verify and name the first broken link), `SigningKeys.java`
    and `SelfSignedCertificate.java` (a keystore, and DER by hand), `V7__signatures_and_retention.sql`
    (the chain trigger), `SignatureChainTests.java` (tampering as the superuser), `SigningKeysTests.java`,
    `workflow/CertificatePdf.java`, `CertificateTests.java`.
16. **Retention without deleting records.** `retention/RetentionRun.java` (one query for what's due,
    one transaction per deletion), `LegalHolds.java` (the shared/exclusive lock), `documents/VersionPurges.java`
    and `Blobs.java` (bytes go last, per-file lock), `UploadService.accept` (restoring deleted content),
    `RetentionTests.java`, `web/src/pages/CompliancePage.tsx`.
17. **Security and the BFF.** `SecurityConfig.java`, `KeycloakClientConfig.java`, `TokenClaims.java`,
    `web/src/auth/session.ts`, `BrowserSessionTests.java`, `SecurityTests.java`, `scripts/smoke-web.ps1`.
18. **Testing with real dependencies.** `TestcontainersConfiguration.java`, `IntegrationTest.java`,
    `TestTokens.java`, `TestUsers.java`, `MutableClock.java`.
19. **Virus scanning, fail closed.** `documents/scanning/ClamAv.java` (a binary protocol over a
    socket, a sealed `Verdict`), `UploadService.scan` and `checkStoredScan`, `VirusScans.java`
    (results per file, quarantine audit), `BackgroundScanJob.java`, `V8__virus_scans.sql`,
    `FakeClamd.java` (a protocol fake on virtual threads), `VirusScanTests.java`,
    `SearchIndexingTests.onlyFilesTheVirusScannerPassedAreRead...`.
20. **Numbers in SQL.** `workflow/ReviewDashboard.java` (`FILTER`, `percentile_cont`, `date_trunc`),
    `DashboardTests.java`, `web/src/lib/dashboard.ts`, `web/src/pages/DashboardPage.tsx`.
21. **A drag-and-drop editor over a validating API.** `web/src/lib/designer.ts` (draft to request and
    back), `web/src/pages/WorkflowDesignerPage.tsx` (dnd-kit sensors, field errors per step),
    `WorkflowDesignerPage.test.tsx`, `DefinitionService.newVersion` (`basedOnVersion`).

**Glossary**

| Term | Meaning here |
|---|---|
| Tenant | One customer company; every row carries its `tenant_id` |
| Row-level security (RLS) | Postgres policies that filter rows per session/transaction setting |
| Access list (ACL) | A folder's entries: principal (user/group/role) + permission |
| Inheritance / wall | A folder applies its parent's entries / a folder with inheritance off doesn't |
| Content-addressed | Stored under the hash of its bytes: same bytes, same key, stored once |
| Presigned URL | A URL carrying its own short-lived signature, so the store accepts it without other credentials |
| Staging key | Where a browser uploads before the API verifies and copies the file to its blob key |
| Optimistic / pessimistic locking | Detect a conflicting change by version number / lock the row while working |
| `SKIP LOCKED` | Take only rows no other transaction holds: safe parallel workers |
| BFF | The API signs the browser in and keeps its tokens; the browser holds only a cookie |
| Workflow definition / version | The steps of a review (who, how they decide, deadlines), immutable per version |
| Review (instance) / task | One run of a workflow on one document version / one approver's decision in one step |
| ANY / ALL / QUORUM | First decision decides / everyone approves / n approvals (rejected once n is out of reach) |
| Delegation / escalation | An approver hands a task to someone else / an overdue step goes to someone who decides alone |
| Outbox | Events stored in the same transaction as the change, delivered after commit, retried on failure |
| Full-text index | Words mapped to the documents containing them (OpenSearch), so a word search doesn't scan every text |
| Analyzer / stemming | How text becomes searchable words: split, lowercase, accents removed, "policies" reduced to "polici" like "policy" |
| Alias | A second name for an index; moving it to a new index switches every reader at once |
| Highlight / snippet | The passages of a document around the matching words, with the matches marked |
| Eventually consistent | The index trails the database by a moment; `pendingChanges` says how much |
| Hash chain | Each entry includes the hash of the one before, so changing any entry breaks every link after it |
| Canonical form | The one exact text that is hashed and signed, so anyone can recompute it |
| Ed25519 | A modern signature algorithm: small keys and signatures, built into Java |
| PKCS#12 / keystore | A password-protected file holding private keys (each with a certificate) |
| Retention policy | How long something is kept before it is deleted |
| Legal hold | An order to keep everything it covers, whatever the retention policy says |
| Tombstone | A record that something was deleted (here `version_purges`), kept instead of the thing |
| ClamAV / clamd | The open-source antivirus engine / its daemon, which scans what it's sent over a socket |
| EICAR test file | A harmless 68-byte string every antivirus reports as a virus, made for testing |
| Quarantine | Keeping a flagged file but refusing to serve or process it |
| Fail closed | When a safety check can't run, refuse (here: no upload accepted without a scan) |
| Median | The middle value: half the decisions took less, half more; unlike the average, one outlier barely moves it |
| Sensor (dnd-kit) | What starts a drag: a pointer moving a few pixels, or Space on a focused handle |

**Exercises**

1. **A typo-proof access list.** Validate USER and GROUP principals with `UserDirectory` (it already
   talks to Keycloak's admin API) when saving an access list; 422 `unknown_principal`. Mind the
   module rule: `folders` may depend on `directory`, not the other way round.
2. **Staging sweep.** A job that lists `{tenant}/staging/` objects older than the upload lifetime
   and deletes those without a PENDING/VERIFYING upload. Test it with `MutableClock`.
3. **Folder moves.** `PUT /api/folders/{id}/parent` (MANAGE on both folders, no cycles; check with
   the recursive CTE), with an audit event listing who gained or lost access.
4. **Version comments in the UI.** Show and filter the history by action, with a Vitest test.
5. **Reminders.** Email the open tasks of a step halfway to its deadline: a job like
   `ReviewEscalationJob`, a `reminded_at` column (new migration), a dedup key per task.
6. **Search by owner and type.** Add `owner` and `mimeType` filters (both are keyword fields
   already) with counts, like the status chips: a `post_filter` and an aggregation each.
7. **Reviewers find what they review.** Include documents the caller has an open task on in the
   search filter (a `bool.should` of the folder filter and a `terms` filter on document ids from
   `ReviewerAccess`), with a test that they disappear once the task is decided.
8. **Key rotation.** A `POST /api/signatures/keys/rotate` for an operator (not a tenant admin: keys
   are shared by all tenants) that adds a new key to the keystore; old signatures keep verifying.
9. **Dispose of archived documents.** A second policy rule: "delete every file of a document archived
   for N days", with the document staying listed. Think through restore and download first.
10. **Rescan when the signatures change.** Put CLEAN files back to PENDING when ClamAV's database
    version (the `engine` column) is older than a week, and let `BackgroundScanJob` do the rest.
    What should happen to a review in progress whose file is quarantined?
11. **Business hours.** Make the dashboard's times count working hours only (a calendar table, or
    `generate_series` over the interval), with a test across a weekend.
12. **Draft workflows.** Save the designer's draft on the server (a `workflow_drafts` table) so two
    admins see each other's unpublished work.

## Status of verification

Last full run (2026-11-24, milestone 5):

- Backend `mvnw -B verify`: Checkstyle, `javac -Werror`, **222 tests green** (unit, module,
  integration and concurrency, against Postgres 18, SeaweedFS 4.53, OpenSearch 3.10 built from
  `infra/opensearch`, Tika 4.2 in Testcontainers, and `FakeClamd`).
- Web: `npm run lint` clean, **69 Vitest tests green**, `npm run build` (tsc + Vite) OK.
- Stack: the milestone 4 stack upgraded in place (`docker compose up -d --build --wait`, nothing
  else); all nine services healthy, ClamAV 1.5.5 included; V8 applied; the background job scanned the
  20 files stored before V8 in its first run (one more, whose bytes retention had deleted, is
  skipped and no longer counted). `demo.ps1` passed (27 steps, twice: once with the escalation,
  once with `-SkipEscalation`): the EICAR test file sent from memory through nginx was refused with
  ClamAV's signature, a reordered workflow version and a stale edit, the dashboard, the background
  scan done. `smoke-web.ps1` passed (11 checks).
- Probed by hand before writing the client: clamd answers `zPING`, `zVERSION` ("ClamAV
  1.5.5/<db version>/<date>"), `stream: OK` for a clean stream, `stream: Eicar-Test-Signature FOUND`
  for EICAR; a 60 MB stream scans fine (`StreamMaxLength` 100 MB); clamd uses about 1 GB of memory.
- Browser (signed in as alice, Chrome in the desktop app's pane, desktop and phone widths):
  - designer: a two-step workflow built, reordered by mouse drag and by keyboard (Space, ArrowUp,
    Space), published as version 1 in the dragged order; edited to versions 2 and 3; the
    unknown-group warning; "Earlier versions";
  - dashboard: totals, tables, the weekly bars (widths set from script, no CSP report), the period
    selector;
  - a document page's "✓ Scanned" badge next to Download, and "File deleted" versions;
  - the Compliance page's scan card (27 clean, 0 waiting, 0 quarantined).
  - Not seen in the browser: a "Quarantined" badge (no file on the stack is infected; making one
    would mean damaging demo data). `DocumentPage.test.tsx` covers it.
- Found in the browser and fixed: publishing an edit didn't return to the list. The editor was keyed
  by the workflow's version, so the list refetch after saving remounted it and TanStack Query
  dropped the per-call `onSuccess`; worse, a background refetch after another admin's publish would
  have re-based the edit silently. The editor now keeps the version it started from
  (`WorkflowDesignerPage.test.tsx` proves the 409). Also: dnd-kit's default announcements named
  steps by internal ids; the Compliance card said uploads "wait" while ClamAV is down (they're
  refused); the hook comment for earlier versions had the order backwards.
- Keyboard dragging needs a moment between Space and the first arrow key: dnd-kit measures the
  steps just after the pick-up. A person never notices; an automated test that presses keys back to
  back sees the step "move" onto itself.

Before that (milestone 4):

- Backend `mvnw -B verify`: Checkstyle, `javac -Werror`, **210 tests green** (unit, module,
  integration and concurrency, against Postgres 18, SeaweedFS 4.53, OpenSearch 3.10 built from
  `infra/opensearch` and Tika 4.2 in Testcontainers).
- Web: `npm run lint` clean, **47 Vitest tests green**, `npm run build` (tsc + Vite) OK.
- Stack (the milestone 3 stack upgraded in place as described under "Run it"; all eight services
  healthy; V7 applied; the keystore created on the `signing-keys` volume, mode 700, app user only):
  `demo.ps1` passed (23 steps: signatures, chain verification, the certificate, tamper detection,
  retention with a legal hold, escalation and an index rebuild included) and `smoke-web.ps1` passed
  (11 checks).
- The certificate PDF from the demo was read back: document facts, both signed decisions marked
  valid, the verification text.
- Browser (signed in as alice): signed decisions and certificate links in earlier reviews, "File
  deleted" in the versions table, the retention cards on folder and document pages, the Compliance
  page (chain verified intact, keys, released hold listed). Earlier milestones' screens were checked
  earlier (see "Known gaps").
- Milestone 3 (unchanged since): the OpenSearch image by hand: only `admin` and `docflow` exist; anonymous requests get 401;
  `docflow` creates, writes, searches, swaps aliases and deletes `docflow-docs-*` indices, and gets
  403 on any other index and on the security API.
- Milestone 3 in the browser: the header search box, the search page (highlights, status chips and
  filtering, a phrase with an exclusion, the admin index card), the search status on the document page.
- Earlier (milestone 2): a fresh import of `docflow-realm.json` into a throwaway Keycloak 26.8 (the
  directory client reads groups, role members and users through the admin API).
