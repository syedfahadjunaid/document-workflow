# DocFlow: document management with an approval workflow

Teams upload documents into folders. Each upload becomes an immutable version, stored once by its
SHA-256, checked byte for byte and scanned for viruses (ClamAV) before it's accepted. Folder access lists decide who can see and
change what. Before a version is published, it goes through a configurable review workflow:
steps of approvers who decide one at a time, all together or by quorum, with delegation, deadlines
and escalation, and email notifications. Admins design workflows by dragging steps into order, and a
dashboard shows who has what waiting and how long approvals take. The text inside the files is searchable (Apache Tika and
OpenSearch), and a search never reveals a document you may not see, not even in a count. Every
approval and rejection is signed and hash-chained, so tampering shows, and comes with a PDF
certificate. Retention policies delete old versions' files unless a legal hold says no. Every
change and download goes into an append-only audit trail. Each company (tenant) only ever sees its
own data, and Postgres itself enforces that.

**All 5 milestones are built** (store and version; the workflow engine; search; signatures and
retention; polish: the workflow designer, the dashboard and virus scanning). See [Roadmap](#roadmap)
and, for what's deliberately left out, "Known gaps" in `AGENTS.md`.

```
                         browser (React SPA, HttpOnly session cookie only)
                                         |
                                 http://localhost:5980
                                         |
                    +-------------------nginx (one origin, strict CSP)-------------------+
                    | /api, /oauth2, /login, /logout              /docflow-blobs/ (signed URLs)
                    v                                                                    v
   Keycloak <--- docs-api (Spring Boot 4.2, Java 25) --- S3 API (server-side) ---> SeaweedFS
   (realm docflow:  |  BFF sign-in, folders + ACLs, uploads,                       (S3 store:
    2 tenants,      |  versions, review workflows, signatures,                      blobs by SHA-256)
    8 demo users;   |  search, retention, audit       signing key: PKCS#12 keystore on its own volume
    admin API read  +--- SMTP, from the outbox ---> Mailpit (catches every email)
    for approvers)  +--- file bytes, streamed ---> ClamAV (scans every upload before it's accepted)
                    +--- file bytes, streamed ---> Apache Tika (reads the text, once ClamAV passed it)
                    +--- REST as user "docflow" ---> OpenSearch (one index per tenant)
                    v
              Postgres 18: row-level security per tenant, append-only versions + audit (triggers),
              column-level grants, composite tenant foreign keys, outboxes, Flyway migrations
```

## What it does

- **Folders and access lists.** Each folder has entries for a user, a group or a role, each with
  VIEW, EDIT or MANAGE. Entries apply to subfolders unless a folder turns inheritance off, and then
  nothing from above gets in. If you can't see a folder or document, it answers 404, as if it
  didn't exist. A tenant ADMIN manages everything in their tenant.
- **Uploads that never go through the API.**
  1. The browser hashes the file (Web Crypto) and asks the API for an upload.
  2. The API checks permission, type and size. It returns a presigned PUT URL with the declared
     SHA-256 signed into it, so the store refuses any other bytes.
  3. The browser uploads straight to the store.
  4. On "complete", the API re-reads the staged object, recomputes the SHA-256, and only then
     records the version.
- **Immutable, content-addressed versions.** File contents are stored at
  `{tenant}/blobs/{sha256}`, so an identical upload is stored once. Deduplication is per tenant on
  purpose: across tenants, "already stored" would leak what another company has. Versions
  are numbered 1, 2, 3 with no gaps, and a new version must be based on the latest one
  (409 `stale_version` otherwise).
- **Virus scanning.** Before an upload becomes a version, the API streams the staged file from
  storage to ClamAV (its own container, clamd's `INSTREAM` protocol).
  - A file ClamAV flags is refused (422 `virus_found`, with the signature), audited and deleted.
  - If ClamAV can't be reached, nothing is accepted (503): the upload waits and can be completed
    once the scanner is back. Unscanned files never become versions.
  - Each stored file is scanned once (files are stored once per tenant, by hash). Files stored
    before scanning existed are scanned by a background job; one it flags is quarantined: it can't
    be downloaded or submitted for review, its text is dropped from search, and admins and auditors
    see it under **Compliance**.
- **Downloads** are short-lived presigned GET URLs that force an attachment with the original file
  name. The API never streams the bytes, and every download is audited.
- **Document lifecycle** (DRAFT, IN_REVIEW, PUBLISHED, ARCHIVED) is an explicit state machine. The
  API tells the UI which actions are allowed (`allowedActions`), so the UI doesn't re-derive the
  rules.
- **Review workflows.** An author submits the latest version for review under a workflow, for
  example Acme's `policy-review`: any one lawyer from group `legal`, then every DIRECTOR within
  48 hours, or else an ADMIN decides.
  - Steps run in order. Within a step the mode is ANY (the first decision decides), ALL (everyone
    approves; one rejection rejects) or QUORUM n (n approvals; rejected once n is out of reach).
  - Approvers are a role, a group, a user or the owner's manager (the `manager` attribute in
    Keycloak), looked up live through Keycloak's admin API.
  - While under review, the document takes no new versions, so reviewers approve exactly what they
    read; reviewers may read it even without folder access. Approval publishes that version; a
    rejection (a reason is required) sends the document back to draft.
  - Nobody reviews their own document. Approvers can delegate a task; an overdue step is escalated
    by a background job to someone who then decides alone. The submitter can withdraw.
  - Each person gets a "My tasks" inbox and emails for new tasks and outcomes (Mailpit locally).
  - Workflow definitions are versioned: a change is a new version, and a running review keeps the
    version it started with.
  - Admins edit workflows in a designer: drag steps into order (or use the arrow buttons or the
    keyboard), pick groups, roles and people from the directory, set deadlines and escalation, and
    read the result as sentences before publishing. The server checks every field and says which
    step a problem is in. A group, role or person the directory doesn't know gets a warning, not a
    refusal (it may be created in Keycloak later); submitting a document under that workflow fails
    until it exists (422 `not_enough_approvers`).
- **Review dashboard** (admins and auditors): open and overdue tasks per approver, each approver's
  decisions and how long they take (average and median), each workflow's outcomes and time from
  submission to approval, and reviews finished per week, for the last 7 to 365 days. Computed in
  SQL on request.
- **Full-text search.** Titles, file names and the text inside PDF, Word, Excel, PowerPoint and
  text files, in every folder you may see.
  - A stored file's text is read by Apache Tika in its own container (a hostile file can crash
    Tika's parser, not the API) and kept in Postgres. Images and scans have no text (no OCR).
  - Every change to a document reaches the index within seconds, through an outbox; the search page
    says when a recent change isn't searchable yet.
  - All words must match; "exact phrase", -exclude and prefix* work; English stemming ("receipt"
    finds "receipts"). Results come with highlighted snippets and counts per status.
  - Permissions are checked inside every query, so a document you can't see appears nowhere: not in
    the results, the snippets, the total or the counts. An access-list change applies to the very
    next search, with nothing to re-index.
  - An admin can rebuild the index from Postgres at any time, with no downtime for searches.
- **Signed decisions.** Every approval and rejection is signed with the server's Ed25519 key, over
  the exact file's SHA-256, the decision, who and when, and the hash of the tenant's previous
  signature: a hash chain.
  - Anyone may check a review's signatures; admins and auditors can verify the whole chain, which
    reports the first entry that was changed, removed or inserted.
  - A decided review has a certificate: a PDF listing the file's hash and every signed decision,
    each checked when the PDF is made.
  - The public keys are published (`/api/signatures/keys`), so signatures can be checked elsewhere.
- **Retention and legal hold.**
  - A folder's retention policy (inherited by its subfolders; the nearest one wins) says how many
    days a replaced version's file is kept. The current and the published version always stay.
  - Deleting removes the file's bytes (unless another document still uses the same file) and its
    extracted text. The version's record, hash, signatures and audit trail stay; downloading it
    answers 410 Gone.
  - An admin can put a folder (with everything below it) or a document on legal hold: nothing it
    covers is deleted until the hold is released. Holds and their releases carry reasons and are
    audited, and so is every deletion.
- **Audit trail**: every change, download, rejected and expired upload, written in the same
  transaction as the change. Auditors see the whole tenant's trail; readers see a document's history.

## Design decisions

| Decision | Why |
|---|---|
| **Three layers of tenant isolation**: Postgres row-level security, composite `(tenant_id, id)` foreign keys, Hibernate `@TenantId` | A filter binds the request's tenant (from the token) after Spring Security, and the API sets `app.tenant_id` with `set_config(..., true)` (local to the transaction) at the start of every transaction. The app's database login doesn't own the tables, so RLS policies apply to every query, including hand-written SQL that forgets the filter. With no tenant set, queries see nothing. |
| **SeaweedFS instead of MinIO** | MinIO's free edition stopped publishing images in October 2025 and was archived in 2026, so it no longer gets security fixes. SeaweedFS (Apache 2.0) is maintained, runs in one container on about 60 MB, and the code only uses the standard S3 API. Swapping the store is a Compose change. |
| **Presigned URLs through nginx on the app's own origin** | A signature covers the host, so URLs are signed for `localhost:5980`. nginx forwards `/docflow-blobs/` to the store with the `Host` header unchanged. There's no CORS, and `connect-src 'self'` stays strict. Blob responses get `Content-Security-Policy: sandbox`, `nosniff` and forced `attachment`, so an uploaded file can never run as a page on the app's origin. |
| **Hash checked twice** | The store refuses a body that doesn't match the signed `x-amz-checksum-sha256`. The API recomputes the hash anyway, so no single component is trusted to have checked. A mismatch is recorded (upload REJECTED, audited) and the staged file is deleted. |
| **"Complete" runs as three short transactions around the storage work** | Claim (PENDING to VERIFYING), verify with no transaction open, then accept (lock the document row, check permission, status and "based on latest", insert the version). No database lock is held while a file is read, and a double click can't create two versions. |
| **Invisible = 404, visible but not allowed = 403** | Ids can't be probed to learn what exists in folders you can't see. |
| **Append-only by trigger and by grant** | Versions, blobs and audit events refuse UPDATE, DELETE and TRUNCATE, even from the superuser. On top of that, the app's login has no UPDATE/DELETE privilege on them. Column-level grants keep, e.g., a document's owner fixed. |
| **Gap-free version numbers in the database** | A trigger checks `number = max + 1`, a unique `(document_id, number)` backs it up, and the API locks the document row first, so a race ends in a clean 409. A deferred constraint trigger refuses to commit a document without a current version. |
| **The API is the web app's backend-for-frontend** | Keycloak code flow with PKCE as a confidential client. Tokens stay in a server-side session (Spring Session JDBC); the browser holds only an HttpOnly cookie, with CSRF double-submit on every change. |
| **A pure review engine** | Every review rule (modes, quorum, delegation, escalation, no self-approval) lives in one package with no Spring and no I/O: `(review state, event) -> (new state, effects)`. Its unit tests run in milliseconds with a fixed clock. A service around it locks the review row, loads, runs the engine, stores, and carries out the effects (publish, notify, audit). |
| **Reviews pinned to a definition version** | Definitions are append-only. Editing a workflow publishes version n+1 (based on the version you read, or 409), so a review in progress never changes rules halfway. |
| **One lock per review** | Every decision locks the review row first. Two lawyers approving an ANY step at the same moment: one decides, the other gets 409 `task_not_pending`. In an ALL step both approvals count. A trigger lets each task be decided only once, as a last line of defence. |
| **Emails through a transactional outbox** | Review events are stored in the same transaction as the decision (Spring Modulith's event publication registry) and delivered after commit, again after a crash. A unique dedup key per email makes a second delivery harmless. |
| **Permissions inside the search query, not in the index** | The index stores each document's folder, not who may see it. Every search adds "tenant = mine and folder in (the folders I may see)" as a filter inside the OpenSearch query. Filtering results afterwards would leak through totals and counts and break paging; storing access lists in the index would mean re-indexing every document under a folder whenever its access list changes. |
| **The index is fed by a transactional outbox, filled by triggers** | Database triggers queue a document in the same transaction as any change to it, so no change can be committed without being queued, whichever code path made it. The indexer sends the document's current state and removes the queue entry only if no newer change arrived meanwhile. The index is eventually consistent and can always be rebuilt from Postgres. |
| **Tika in its own container; text kept in Postgres** | Parsing untrusted files is the riskiest code here; it runs outside the API. The text is stored per file hash, so identical files are read once and a rebuild doesn't re-read anything. |
| **OpenSearch with least privilege** | A trimmed image (only the security plugin) without the demo users and their public passwords. The API signs in as `docflow`, which may only touch indices named `docflow-docs-*`; the tests run against the same image and role. One index per tenant, behind aliases, so a rebuild swaps indices atomically. |
| **Highlights as plain-text segments** | OpenSearch marks matches with two private-use Unicode characters; the API splits snippets into "matched / not matched" text segments and React renders them as text. Snippets come from uploaded files, so they're never handled as HTML. |
| **The user directory is Keycloak, read-only** | Groups, role members and managers are looked up when a step starts, with a dedicated client that may only read users, always filtered to the caller's tenant. If Keycloak can't answer, the API says 503 instead of starting a review with nobody in it. |
| **Signatures in a per-tenant hash chain** | Each entry signs its own content plus the previous entry's hash, so changing, removing or inserting any entry breaks every link after it, and verification names the first broken one. Appending takes an advisory lock per tenant and happens in the decision's own transaction: no decision is committed unsigned. A trigger also refuses entries that don't continue the chain. |
| **The signing key lives outside the database** | A PKCS#12 keystore on the API's own volume, created on first start and protected by a password from `.env`. Verification trusts only the keystore's keys, never the database, so full write access to Postgres isn't enough to forge history. (The JDK can't create the certificate PKCS#12 needs, so the API writes a minimal self-signed one itself, about 50 lines of DER.) |
| **Certificates are generated, not stored** | The PDF (OpenPDF) is built from the signatures on request, and checks them as it goes, so it can't disagree with them. |
| **Retention deletes bytes, never records** | A deleted version keeps its row, hash, signatures and audit trail; a tombstone table says its file is gone. Nothing append-only is ever deleted, so no exception to those rules was needed. Bytes go only when no remaining version uses them (files are stored once per tenant), with a lock per stored file so an upload reusing it and the decision to delete it can't interleave; uploading deleted content again stores it anew. |
| **Holds win, even against a run in progress** | Placing or releasing a hold takes an exclusive per-tenant lock; every single deletion takes it shared and re-checks policy and holds first. Once a hold is placed, nothing it covers is deleted. |
| **Virus scanning fails closed, in storage, once per file** | The API scans the staged object before recording the version, the same way it re-checks the hash: nothing unscanned is ever accepted, and if ClamAV is down the answer is 503, not "accept now, scan later". The result is kept per stored file (`blob_scans`), so "already stored" content isn't scanned again, but content stored before scanning existed is scanned before it's reused. ClamAV gets the bytes over clamd's TCP protocol, streamed in 64 KB chunks, so the API never holds a file in memory. |
| **Quarantine, not deletion** | A file the background scan flags stays where it is (versions and blobs are append-only), but it can't be downloaded or put under review, and Tika never reads it: text extraction only takes files ClamAV passed. Malware is made to break parsers, and Tika is a big parser. |
| **The dashboard is SQL, computed on request** | `count(*) FILTER`, `avg` and `percentile_cont(0.5)` (median) over tasks and reviews, per tenant under row-level security. No separate metrics store to keep in sync. Medians next to averages, because one review that sat for a month skews an average. |
| **The designer is a form over the same API** | The web app keeps a draft, reorders it with dnd-kit (pointer and keyboard sensors, plus arrow buttons), and publishes it through the same endpoints a script would use, based on the version it loaded (409 if another admin was quicker). Validation stays on the server, which names fields like `steps[1].approvers.value`, and the designer shows each message at that step. |
| **Modular monolith** | `shared`, `audit`, `storage`, `folders`, `documents`, `directory`, `workflow`, `notifications`, `search`, `signatures`, `retention`. Spring Modulith's `ModularityTests` fails the build on a cycle or on use of another module's internals. Reviewers' read access is an interface in `documents` that `workflow` implements, so the dependency only goes one way. |

## Run it

Needs Docker Desktop and Windows PowerShell (no JDK, Maven or Node needed). These ports must be free
on 127.0.0.1: **5980** (web), **8980** (API), **8981** (Keycloak), **58432** (Postgres),
**59000** (S3), **51026** and **58026** (Mailpit SMTP and web UI), **59200** (OpenSearch), **59998**
(Tika), **53310** (ClamAV). Give Docker about 8 GB of memory (the stack uses about 3.5 GB, ClamAV's
virus database about 1 GB of it). ClamAV updates its database when the machine is online; the image ships one, so it
works offline too.

```powershell
.\scripts\init-env.ps1                    # once: .env with random secrets (git-ignored)
docker compose up -d --build --wait       # first time 5-10 min
.\scripts\demo.ps1                        # the end-to-end flow (below); files land in .\out\
.\scripts\smoke-web.ps1                   # signs in like a browser, checks CSRF and sign-out
```

Open http://localhost:5980 and sign in as a demo user. The password is `DEMO_USER_PASSWORD` in `.env`.

| User | Tenant | Role / groups | Can |
|---|---|---|---|
| `alice` | Acme | ADMIN | everything in Acme: root folders, all access lists |
| `fred` | Acme | group `finance` | whatever folders grant `finance` (in the demo: EDIT on Policies) |
| `liam`, `lena` | Acme | group `legal` | in the demo: VIEW on Policies |
| `dora` | Acme | role DIRECTOR, group `directors` | in the demo: the Board folder |
| `audrey` | Acme | AUDITOR | the whole audit trail, no folders |
| `gary` | Globex | ADMIN | everything in Globex, nothing in Acme |
| `gwen` | Globex | group `finance` | Globex folders that grant `finance` |

API docs: http://localhost:8980/swagger-ui.html ("Authorize" with a token from
`.\scripts\get-token.ps1 fred`). Keycloak admin: http://localhost:8981 (`admin` /
`KEYCLOAK_ADMIN_PASSWORD`). Every email the app sends: http://localhost:58026 (Mailpit). The search
index: http://localhost:59200 (`admin` / `OPENSEARCH_ADMIN_PASSWORD`). Rebuild it from Postgres with
`.\scripts\rebuild-search-index.ps1`. Admins and auditors find the signature chain, the signing keys,
legal holds, virus scanning and "run retention now" under **Compliance**, and the review numbers
under **Dashboard**. Admins create and edit workflows under **Workflows**.

Already ran an earlier milestone? `AGENTS.md` ("Run it") has the upgrade steps that keep your data.

### The demo flow (`scripts/demo.ps1`)

1. alice creates "Policies" (finance EDIT, legal VIEW, DIRECTOR VIEW) and, inside it, "Board only"
   with inheritance off (DIRECTOR only).
2. fred uploads a policy PDF. It's hashed locally, PUT to storage through nginx, verified by the
   API and scanned by ClamAV (clean).
3. The identical file uploaded again as another document is `alreadyStored`: nothing is uploaded.
4. Full-text search: within seconds, liam finds both documents by words from inside the PDF, with the
   matches highlighted. dora uploads board minutes with the same words to "Board only": dora finds
   three documents, liam still two, gary (Globex) none.
5. Tampered bytes are refused by the store (400), and the upload can't be completed (409).
6. Virus scanning: fred uploads the EICAR antivirus test file (built in memory, never written to
   disk); completing it gets 422 `virus_found` with ClamAV's signature, and an audit entry.
7. Version 2 is accepted; an upload still based on version 1 gets 409 `stale_version`.
8. liam (VIEW) downloads version 1 through a signed URL and its SHA-256 matches. He can't upload (403).
9. liam can't see "Board only" (404); dora can.
10. gary (Globex ADMIN) gets 404 on Acme's document, and 0 search results.
11. Archive: the document is hidden and a new version is refused (409). Then restore.
12. fred submits version 2 for `policy-review`: tasks for liam and lena (legal, ANY). An upload
    during the review gets 409.
13. liam approves: lena's task closes and the director step starts (dora).
14. dora rejects; without a reason that's 422. The document is a draft again.
15. fred uploads version 3 and submits again. lena delegates her task to audrey (delegating to
    fred, the author, gets 422).
16. audrey approves for legal (she can read the document without folder access), dora approves:
    the document is published at version 3.
17. Every decision was signed: audrey (AUDITOR) verifies the chain, intact.
18. fred downloads the approval certificate (PDF) to `out\`.
19. Tampering: a signed decision is changed in the database as the Postgres superuser, with
    triggers off. Verification names that entry ("altered"); it's put back, and the chain is intact
    again.
20. Retention: alice sets "keep replaced versions 0 days" on Policies and puts the travel policy on
    legal hold. Nothing of it is deleted. She releases the hold: v1's and v2's files go, v3 (current
    and published) stays, downloading v1 gives 410, and the copy that shares v1's bytes still
    downloads.
21. The emails for all of this are in Mailpit.
22. Escalation: a workflow whose step is due within a minute is not decided in time; the background
    job hands it to alice, who approves alone (`-SkipEscalation` skips the 1.5-minute wait).
23. The designer's API: alice publishes a workflow, then version 2 with its steps reordered; an edit
    still based on version 1 gets 409.
24. The dashboard (audrey): open and overdue tasks, the policy reviews' outcomes and median time to
    approval, dora's decisions.
25. Files stored before virus scanning existed have all been scanned by the background job.
26. alice rebuilds the search index from Postgres; the same searches still find the same documents.
27. audrey reads the audit trail: the deletions, the hold, the certificate, the review.

## Tests

```powershell
# Backend: Checkstyle, javac -Werror, unit + integration tests against real Postgres, SeaweedFS,
# OpenSearch and Tika (Testcontainers), and a fake clamd; ~10 min, the first run downloads Maven dependencies and
# builds the OpenSearch image (that's why the whole repository is mounted)
docker run --rm -v "${PWD}:/workspace" -v document-workflow-m2:/root/.m2 -v /var/run/docker.sock:/var/run/docker.sock -e TESTCONTAINERS_HOST_OVERRIDE=host.docker.internal -w /workspace/services/docs-api eclipse-temurin:25-jdk sh mvnw -B verify

# Web: lint, Vitest, typecheck + build (Node 24)
cd web; npm ci; npm run lint; npm test; npm run build; cd ..
```

What the tests prove (selection):

- **Uploads**:
  - a verified upload becomes v1, stored under its hash;
  - identical content is stored once, per tenant;
  - wrong bytes are refused by the store, and a recomputed-hash mismatch is rejected, audited and
    deleted;
  - completing twice is idempotent;
  - only the uploader can complete;
  - type and size limits;
  - expired uploads can't be completed.
- **Races**: two new versions based on the same version end with exactly one 200 and one 409
  (versions 1, 2 and nothing else); a double "complete" of one upload records one version.
- **Permissions**: inheritance, walls, the highest level wins, groups, roles, admins,
  invisible = 404, lockout protection on access lists, and stale access-list edits refused.
- **Tenancy**:
  - RLS hides another tenant's rows from hand-written SQL;
  - with no tenant set, queries see nothing;
  - RLS refuses inserts for another tenant;
  - the tenant setting doesn't outlive its transaction;
  - composite foreign keys stop cross-tenant links even for the superuser.
- **Immutability**: versions, blobs and the audit trail refuse UPDATE/DELETE/TRUNCATE (even from the
  superuser); the app's login lacks those privileges; version numbers can't skip; a document can't
  commit without a version.
- **Security**: wrong audience or issuer gives 401; CSRF is required for browser sessions;
  sign-in uses PKCE; sign-out returns Keycloak's logout URL.
- **Review engine** (plain unit tests): ANY, ALL and QUORUM outcomes, including "rejected once the
  quorum is out of reach"; steps in order; the author never gets a task; a delegate decides in the
  original approver's place; an overdue step is escalated and decided alone; a rejection needs a
  comment; a finished review takes no more decisions.
- **Reviews end to end**: submit, reject, resubmit, approve and publish; no new versions under
  review; nobody reviews their own document; only the assignee decides, once; withdraw; quorum;
  the owner's manager as approver; a review keeps its definition version; approvers who left
  meanwhile; reviewers read without folder permission; another tenant sees no reviews or tasks.
- **Races**: two simultaneous approvals in an ANY step: exactly one wins; in an ALL step: both count.
- **Escalation job**: an overdue step goes to its escalation approver (or the owner's manager); a
  step without a deadline never escalates.
- **Definitions**: per tenant, versioned (old versions stay), admins only, validated, and
  append-only even for hand-written SQL.
- **Search permissions**: a document in a folder the reader can't see appears in no result, snippet,
  total or count; access-list changes (granting, revoking, a wall) apply to the next search without
  re-indexing; other tenants find nothing.
- **Search indexing**: real PDF, Word and text files are read by Tika (images: no text; a broken
  PDF: "unreadable"); renames, new versions, archiving and restoring reach the index; a change made
  while the document is being indexed isn't lost; snippets are plain text even when the file
  contains HTML or fake highlight markers; the status filter narrows hits but not the counts.
- **Search operations**: an admin's rebuild swaps in a new index (old one deleted, other tenants
  untouched, audited) and the indexer writes to it afterwards; a deleted index is recreated and
  refilled; OpenSearch down means 503 for searches and a later retry for queued documents; a file
  Tika never answers for is given up on after five attempts and stays findable by title.
- **Signatures**: every approval and rejection is signed over the exact file's hash; simultaneous
  decisions are chained one after the other; a changed field ("altered"), a re-hashed entry
  ("bad_signature"), a removed entry ("missing") and a foreign key ("unknown_key") are each reported
  as the first broken link; the database refuses changes and entries that don't continue the chain;
  the keystore survives restarts, refuses a wrong password, and its hand-written certificate passes
  the JDK's X.509 parser and signature check.
- **Certificates**: an approved review's PDF names the file's hash and every signed decision; a
  rejected one is a "review record"; reviews in progress have none; only people who may see the
  document get one; issuing one is audited.
- **Retention**: replaced versions go after the period and not before; the current and published
  versions stay; the nearest policy wins; holds on a document or any folder above it stop
  deletion until released; bytes another document uses stay; deleted content uploaded again is
  stored again; deleted versions answer 410; only admins change policies and holds; deletion
  records and released holds are append-only.
- **Virus scanning** (against a fake clamd speaking the real protocol, which flags EICAR): an
  infected upload is refused, audited and never stored; while the scanner is down nothing is
  accepted and the upload can be completed later; content stored before scanning is scanned when an
  upload reuses it; the background job scans older files, quarantines a flagged one (no download,
  no review, refused when uploaded again, its text dropped from search) and waits while the scanner
  is down; Tika only reads files the scanner passed.
- **Dashboard**: open and overdue tasks per approver, decisions with average and median times,
  per-workflow outcomes and approval times, weeks; only admins and auditors; another tenant's
  reviews never count.
- **Web** (Vitest): the designer turns a published version into a draft and back, reorders steps,
  shows the server's message at the right step, keeps the version an edit started from (another
  admin's publish meanwhile is a 409, not an overwrite) and warns about unknown names; durations and weeks for the dashboard; scan
  badges, with no download for a quarantined file.
- **Notifications and directory**: a redelivered event sends no second email; outcomes go to the
  author and the submitter once; the directory filters by tenant and enabled users, reuses its
  token, and treats Keycloak failing as an error rather than "nobody".

## Roadmap

1. ~~**Store and version**: folders, access lists, presigned upload and download, immutable hashed
   versions, audit trail, Keycloak sign-in, basic UI.~~ Done.
2. ~~**Workflow engine**: versioned, data-driven definitions; instances pinned to their definition
   version; a pure state machine (sequential steps, parallel ALL/ANY/quorum, rejection,
   delegation); escalation worker (`SKIP LOCKED`); email notifications (Mailpit).~~ Done.
3. ~~**Search**: Tika extraction worker, an OpenSearch index fed through an outbox,
   permission-filtered search with highlights, an index rebuild command.~~ Done.
4. ~~**Signatures and retention**: hash-chained signed approvals with a verify endpoint, a PDF
   approval certificate, retention policies and legal hold.~~ Done.
5. ~~**Polish**: a workflow designer UI, dashboards, ClamAV virus scanning.~~ Done.

`AGENTS.md` has the detailed status, invariants and a learning guide.
