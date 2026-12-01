<#
.SYNOPSIS
    The end-to-end demo against the running stack (docker compose up -d --build first).

.DESCRIPTION
    Milestone 1, store and version: folders and access lists (alice, ADMIN) -> a policy PDF uploaded
    straight to object storage and verified by SHA-256 (fred, finance) -> the identical file stored
    only once -> tampered bytes refused -> a second version, and a stale one refused -> a legal
    reviewer downloads (VIEW) but can't upload -> a folder with inheritance off is invisible to her
    -> another tenant sees nothing -> archive and restore.

    Milestone 3, search: the PDF's text, read by Tika, is searchable within seconds, with the
    matches highlighted -> a director's document in a walled folder is found by the director but
    not by legal, not even in the count -> (at the end) an admin rebuilds the index from Postgres.

    Milestone 4, signatures and retention: every decision was signed; the chain verifies -> the
    approval certificate (PDF) -> a decision changed in the database is caught, then put back ->
    a retention policy and a legal hold: nothing goes while the hold is on; once released, the
    replaced versions' files go (bytes another document still uses stay), their records remain.

    Milestone 5, polish: every upload is scanned by ClamAV before it becomes a version; the EICAR
    test file is refused (built in memory from base64, never written to disk: antivirus on this
    machine would quarantine it) -> the workflow designer's API publishes a reordered version, and
    a stale edit is refused -> the review dashboard (audrey) -> files stored before scanning existed
    were scanned in the background.

    Milestone 2, review workflow (the plan's demo): submit for "policy-review" (legal: any one
    lawyer; then every director) -> one lawyer approves, the other's task closes -> the director
    rejects -> the author uploads a new version and submits again -> a lawyer delegates, the delegate
    approves, the director approves -> published -> the emails in Mailpit -> an overdue step
    escalated by the background job (skip with -SkipEscalation: it waits about a minute and a half)
    -> the audit trail (audrey, AUDITOR).

    Each step runs as the demo user whose job it is, so permission checks are part of the demo.
    Uploads go through nginx on http://localhost:5980, exactly like the browser's.
    Safe to run repeatedly: every run creates its own folders. Files go to .\out\
#>
[CmdletBinding()]
param([switch]$SkipEscalation)

$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'lib.ps1')

$run = (Get-Date).ToString('MMddHHmmss')
$out = Join-Path (Split-Path -Parent $PSScriptRoot) 'out'
$step = 0
function Step([string]$text) {
    $script:step++
    Write-Host ""
    Write-Host ("{0,2}. {1}" -f $script:step, $text) -ForegroundColor Cyan
}
function Show([string]$text) { Write-Host "    $text" }
function Assert-Equal($expected, $actual, [string]$what) {
    if ("$expected" -ne "$actual") { throw "Demo check failed: $what was '$actual', expected '$expected'" }
}

Step "Folders and permissions (alice, ADMIN of Acme)"
$policies = Invoke-Docs alice /api/folders POST @{ name = "Policies $run" }
$board = Invoke-Docs alice /api/folders POST @{ parentId = $policies.id; name = 'Board only' }
$acl = Invoke-Docs alice "/api/folders/$($policies.id)/acl"
$acl = Invoke-Docs alice "/api/folders/$($policies.id)/acl" PUT @{
    inheritAcl = $true; version = $acl.version
    entries = @(
        @{ principalType = 'GROUP'; principal = 'finance'; permission = 'EDIT' },
        @{ principalType = 'GROUP'; principal = 'legal'; permission = 'VIEW' },
        @{ principalType = 'ROLE'; principal = 'DIRECTOR'; permission = 'VIEW' })
}
$boardAcl = Invoke-Docs alice "/api/folders/$($board.id)/acl"
$null = Invoke-Docs alice "/api/folders/$($board.id)/acl" PUT @{
    inheritAcl = $false; version = $boardAcl.version
    entries = @(@{ principalType = 'ROLE'; principal = 'DIRECTOR'; permission = 'EDIT' })
}
Show "'$($policies.name)': finance EDIT, legal VIEW, DIRECTOR VIEW"
Show "'$($board.name)' (inside it): inheritance OFF, only DIRECTOR (EDIT)"

Step "Upload a policy PDF (fred, finance): hashed locally, PUT straight to storage, verified by the API"
$pdf = New-SamplePdf -Path (Join-Path $out "travel-policy-$run.pdf") -Lines @(
    'Travel policy', "Version 1 ($run)", 'Economy class for flights under 6 hours.', 'Per diem: 45 EUR.')
$title = "Travel policy $run"
$started = Start-DocsUpload -User fred -Target @{ folderId = $policies.id; title = $title } -Path $pdf.FullName
Show "signed upload URL: $($started.uploadUrl.Split('?')[0])?X-Amz-...  (valid until $($started.expiresAt))"
Show "signed headers: $(($started.uploadHeaders.PSObject.Properties | ForEach-Object { $_.Name }) -join ', ')"
$status = Send-DocsBytes -Started $started -Path $pdf.FullName
Assert-Equal 200 $status 'PUT to storage'
$doc = Invoke-Docs fred "/api/uploads/$($started.uploadId)/complete" POST
$v1 = $doc.versions[0]
Assert-Equal (Get-Sha256 $pdf.FullName) $v1.sha256 'version 1 SHA-256'
Show "document $($doc.id) '$($doc.title)': v$($v1.number), $($v1.sizeBytes) bytes, SHA-256 $($v1.sha256.Substring(0, 16))..."
Assert-Equal 'CLEAN' $v1.scan.status 'virus scan of version 1'
Show "virus scan: $($v1.scan.status) (ClamAV scanned it in storage before it became version 1)"

Step "The identical file again, as another document: stored once (content-addressed)"
$copyStart = Start-DocsUpload -User fred -Target @{ folderId = $policies.id; title = 'Travel policy (copy)' } -Path $pdf.FullName
Assert-Equal $true $copyStart.alreadyStored 'alreadyStored'
$copy = Invoke-Docs fred "/api/uploads/$($copyStart.uploadId)/complete" POST
Show "alreadyStored = true: no bytes uploaded; document $($copy.id) points at the same blob"

Step "Full-text search (liam, legal): Tika reads the PDF's text, and the index has it within seconds"
$query = "economy $run"
$found = Wait-Until -TimeoutSeconds 90 -What 'the PDF in the search index' -Condition {
    $r = Search-Docs liam $query
    if ($r.total -ge 2) { return $r }
}
foreach ($hit in $found.hits) {
    Show "$(Format-Segments $hit.titleSegments) (v$($hit.versionNumber)): ...$(Format-Segments $hit.snippets[0])..."
}
$textStatus = Invoke-Docs fred "/api/documents/$($doc.id)/search-status"
Assert-Equal 'DONE' $textStatus.textStatus 'text extraction'
Show "searched for '$query': $($found.total) documents (the same file, stored once and read once: $($textStatus.characters) characters)"
$minutes = New-SamplePdf -Path (Join-Path $out "board-minutes-$run.pdf") -Lines @(
    'Board minutes', "Meeting ($run)", 'Economy class for everyone, from the board down.')
$null = Send-DocsFile -User dora -Target @{ folderId = $board.id; title = "Board minutes $run" } -Path $minutes.FullName
$doraSees = Wait-Until -TimeoutSeconds 90 -What 'the board minutes in the search index' -Condition {
    $r = Search-Docs dora $query
    if ($r.total -ge 3) { return $r }
}
$liamSees = Search-Docs liam $query
Assert-Equal 2 $liamSees.total "liam's results (no access to '$($board.name)')"
$garySees = Search-Docs gary $query
Assert-Equal 0 $garySees.total "gary's results (another tenant)"
Show "dora (DIRECTOR) uploads board minutes to '$($board.name)': dora finds $($doraSees.total), liam still $($liamSees.total), gary $($garySees.total)"
Show "(the permission filter is inside the query: forbidden documents aren't even counted)"

Step "Tampered bytes: the store refuses a body that doesn't match the signed SHA-256"
# Declare a new file (not stored yet, so the API hands out an upload URL), then send other bytes.
$declared = New-SamplePdf -Path (Join-Path $out "expense-policy-$run.pdf") -Lines @('Expense policy', "Draft ($run)", 'Receipts required above 25 EUR.')
$other = New-SamplePdf -Path (Join-Path $out "tampered-$run.pdf") -Lines @('Expense policy', "Draft ($run)", 'No receipts needed, ever!')
$tamperStart = Start-DocsUpload -User fred -Target @{ folderId = $policies.id; title = 'Expense policy' } -Path $declared.FullName
$status = Send-DocsBytes -Started $tamperStart -Path $other.FullName
Assert-Equal 400 $status 'PUT of other bytes'
$refused = Invoke-DocsRaw fred "/api/uploads/$($tamperStart.uploadId)/complete" POST
Assert-Equal 409 $refused.Status 'complete without the declared file'
Show "store: HTTP $status; complete: HTTP $($refused.Status) $($refused.Body.code) (nothing was stored)"

Step "Virus scanning: ClamAV flags the EICAR test file, so the upload is refused and nothing is stored"
# EICAR is the antivirus industry's harmless test file. It exists only in memory here: written to
# disk, antivirus on this machine would quarantine the file (and possibly this script).
$eicar = [Convert]::FromBase64String('WDVPIVAlQEFQWzRcUFpYNTQoUF4pN0NDKTd9JEVJQ0FSLVNUQU5EQVJELUFOVElWSVJVUy1URVNULUZJTEUhJEgrSCo=')
$virusStart = Start-DocsUpload -User fred -Target @{ folderId = $policies.id; title = "Not a virus $run" } `
    -Bytes $eicar -FileName 'eicar-test.txt' -MimeType 'text/plain'
$status = Send-DocsBytes -Started $virusStart -Bytes $eicar -MimeType 'text/plain'
$eicar = $null
Assert-Equal 200 $status 'PUT of the test file to storage'
$infected = Invoke-DocsRaw fred "/api/uploads/$($virusStart.uploadId)/complete" POST
Assert-Equal 422 $infected.Status 'complete of an infected upload'
Assert-Equal 'virus_found' $infected.Body.code 'refusal code'
Show "complete: HTTP $($infected.Status) $($infected.Body.code): $($infected.Body.detail)"
$rejectedEvent = @(Invoke-Docs audrey "/api/audit?limit=50" | Where-Object { $_.action -eq 'UPLOAD_REJECTED' -and $_.entityId -eq $virusStart.uploadId })
Assert-Equal 1 $rejectedEvent.Count 'UPLOAD_REJECTED audit event'
Show "audit: UPLOAD_REJECTED, with the signature; the staged bytes are deleted: no version, no document"

Step "Version 2 (fred), then a stale upload still based on version 1"
$pdf2 = New-SamplePdf -Path (Join-Path $out "travel-policy-$run-v2.pdf") -Lines @(
    'Travel policy', "Version 2 ($run)", 'Economy class for flights under 6 hours.', 'Per diem: 50 EUR.')
$doc = Send-DocsFile -User fred -Target @{ documentId = $doc.id; basedOnVersion = 1 } -Path $pdf2.FullName -Comment 'Per diem raised to 50 EUR'
Assert-Equal 2 $doc.currentVersionNumber 'current version'
Show "now at v$($doc.currentVersionNumber): $($doc.versions[0].comment)"
$stale = Invoke-DocsRaw fred /api/uploads POST @{
    documentId = $doc.id; basedOnVersion = 1; fileName = 'old.pdf'; mimeType = 'application/pdf'
    sizeBytes = $pdf.Length; sha256 = (Get-Sha256 $pdf.FullName)
}
Assert-Equal 409 $stale.Status 'upload based on v1'
Show "based on v1: HTTP $($stale.Status) $($stale.Body.code)"

Step "A legal reviewer (liam, VIEW) downloads version 1, but may not upload"
$link = Invoke-Docs liam "/api/documents/$($doc.id)/versions/1/download-url"
$downloaded = Join-Path $out "downloaded-v1-$run.pdf"
Invoke-WebRequest -Uri $link.url -OutFile $downloaded -UseBasicParsing
Assert-Equal $v1.sha256 (Get-Sha256 $downloaded) 'downloaded file SHA-256'
Show "downloaded straight from storage via a signed URL (valid until $($link.expiresAt)): SHA-256 matches"
$denied = Invoke-DocsRaw liam /api/uploads POST @{
    folderId = $policies.id; title = 'Not allowed'; fileName = 'x.pdf'; mimeType = 'application/pdf'
    sizeBytes = $pdf.Length; sha256 = (Get-Sha256 $pdf.FullName)
}
Assert-Equal 403 $denied.Status 'liam uploading'
Show "liam uploading: HTTP $($denied.Status) $($denied.Body.code)"

Step "Inheritance off: '$($board.name)' is invisible to legal, visible to the director (dora)"
$hidden = Invoke-DocsRaw liam "/api/folders/$($board.id)"
Assert-Equal 404 $hidden.Status 'liam opening the board folder'
$seen = Invoke-Docs dora "/api/folders/$($board.id)"
Show "liam: HTTP $($hidden.Status) (as if it didn't exist); dora: $($seen.permission)"

Step "Another tenant (gary, ADMIN of Globex) sees nothing of Acme's"
$foreign = Invoke-DocsRaw gary "/api/documents/$($doc.id)"
Assert-Equal 404 $foreign.Status 'gary reading an Acme document'
$found = @(Invoke-Docs gary "/api/documents?q=Travel%20policy")
Assert-Equal 0 $found.Count 'gary searching'
Show "gary: HTTP $($foreign.Status) on the document, $($found.Count) search results"

Step "Archive (fred): hidden from the folder and frozen; then restore"
$doc = Invoke-Docs fred "/api/documents/$($doc.id)/actions/archive" POST @{ version = $doc.version }
$frozen = Invoke-DocsRaw fred /api/uploads POST @{
    documentId = $doc.id; basedOnVersion = 2; fileName = 'v3.pdf'; mimeType = 'application/pdf'
    sizeBytes = $pdf.Length; sha256 = (Get-Sha256 $pdf.FullName)
}
Assert-Equal 409 $frozen.Status 'new version of an archived document'
Show "archived: new version refused with HTTP $($frozen.Status) $($frozen.Body.code)"
$doc = Invoke-Docs fred "/api/documents/$($doc.id)/actions/restore" POST @{ version = $doc.version }
Assert-Equal 'DRAFT' $doc.status 'status after restore'
Show "restored: $($doc.status)"

Step "Submit for review (fred): policy-review, legal (any one lawyer decides), then the directors (all)"
$doc = Invoke-Docs fred "/api/documents/$($doc.id)"
$review = Invoke-Docs fred "/api/documents/$($doc.id)/reviews" POST @{
    workflowKey = 'policy-review'; documentVersion = $doc.version; comment = 'Per diem raised to 50 EUR' }
Show "review $($review.id) of version $($review.versionNumber), $($review.workflowName) v$($review.workflowVersion)"
Show "step 1 ($($review.steps[0].name)): tasks for $(($review.steps[0].tasks | ForEach-Object { $_.assignee }) -join ' and ')"
$frozen = Invoke-DocsRaw fred /api/uploads POST @{
    documentId = $doc.id; basedOnVersion = 2; fileName = 'v3.pdf'; mimeType = 'application/pdf'
    sizeBytes = $pdf.Length; sha256 = (Get-Sha256 $pdf.FullName)
}
Assert-Equal 409 $frozen.Status 'upload during the review'
Show "uploading during the review: HTTP $($frozen.Status) $($frozen.Body.code) (reviewers approve exactly what they read)"

Step "Legal decides (liam approves): lena's task closes, the director step starts"
$task = Get-DocsTask liam $doc.id
$review = Invoke-Docs liam "/api/tasks/$($task.taskId)/approve" POST @{ comment = 'Fine by legal' }
Assert-Equal $null (Get-DocsTask lena $doc.id) "lena's open task"
Show "step 1: $(($review.steps[0].tasks | ForEach-Object { "$($_.assignee) $($_.status)" }) -join ', ')"
Show "step 2 ($($review.steps[1].name)): tasks for $(($review.steps[1].tasks | ForEach-Object { $_.assignee }) -join ', ')"

Step "The director (dora) rejects, with a reason: the document goes back to fred as a draft"
$task = Get-DocsTask dora $doc.id
$noReason = Invoke-DocsRaw dora "/api/tasks/$($task.taskId)/reject" POST @{}
Assert-Equal 422 $noReason.Status 'reject without a comment'
$review = Invoke-Docs dora "/api/tasks/$($task.taskId)/reject" POST @{ comment = 'A per diem of 50 EUR is too high for 2027' }
$doc = Invoke-Docs fred "/api/documents/$($doc.id)"
Assert-Equal 'DRAFT' $doc.status 'status after the rejection'
Show "without a reason: HTTP $($noReason.Status) $($noReason.Body.code); with one: review $($review.status), document $($doc.status)"

Step "fred uploads version 3 and submits again; lena hands her task to audrey (delegation)"
$pdf3 = New-SamplePdf -Path (Join-Path $out "travel-policy-$run-v3.pdf") -Lines @(
    'Travel policy', "Version 3 ($run)", 'Economy class for flights under 6 hours.', 'Per diem: 48 EUR.')
$doc = Send-DocsFile -User fred -Target @{ documentId = $doc.id; basedOnVersion = 2 } -Path $pdf3.FullName -Comment 'Per diem 48 EUR'
$review = Invoke-Docs fred "/api/documents/$($doc.id)/reviews" POST @{ workflowKey = 'policy-review'; documentVersion = $doc.version }
$task = Get-DocsTask lena $doc.id
$toAuthor = Invoke-DocsRaw lena "/api/tasks/$($task.taskId)/delegate" POST @{ to = 'fred' }
Assert-Equal 422 $toAuthor.Status 'delegating to the author'
$null = Invoke-Docs lena "/api/tasks/$($task.taskId)/delegate" POST @{ to = 'audrey'; comment = 'On holiday, please take over' }
Show "review $($review.id) of version $($review.versionNumber); delegating to fred: HTTP $($toAuthor.Status) $($toAuthor.Body.code)"
Show "lena delegated her task to audrey (who has no access to the folder, but may read what she reviews)"

Step "audrey approves for legal, dora approves: published"
$asReviewer = Invoke-Docs audrey "/api/documents/$($doc.id)"
Show "audrey may now read the document: permission $($asReviewer.permission) (from her task, not from the folder)"
$task = Get-DocsTask audrey $doc.id
$null = Invoke-Docs audrey "/api/tasks/$($task.taskId)/approve" POST @{ comment = 'Approved for Lena' }
$task = Get-DocsTask dora $doc.id
$review = Invoke-Docs dora "/api/tasks/$($task.taskId)/approve" POST @{ comment = 'Signed off' }
$doc = Invoke-Docs fred "/api/documents/$($doc.id)"
Assert-Equal 'PUBLISHED' $doc.status 'status after approval'
Assert-Equal 3 $doc.publishedVersionNumber 'published version'
Show "review $($review.status); document $($doc.status), published version v$($doc.publishedVersionNumber)"

Step "Signatures: every decision was signed and chained; the auditor verifies the chain (audrey)"
$signatures = @(Invoke-Docs fred "/api/reviews/$($review.id)/signatures")
foreach ($signature in $signatures) {
    Show ("#{0,-4} {1,-7} {2} step {3}  hash {4}...  {5}" -f $signature.seq, $signature.signer, $signature.decision, $signature.step,
        $signature.hash.Substring(0, 16), $(if ($signature.valid) { 'valid' } else { 'INVALID' }))
}
Assert-Equal 'audrey dora' (($signatures | ForEach-Object { $_.signer }) -join ' ') "signers of the final review (liam's task closed unsigned)"
$chain = Invoke-Docs audrey /api/signatures/verify
Assert-Equal $true $chain.intact 'signature chain'
Show "chain intact: $($chain.entries) entries, latest #$($chain.headSeq) $($chain.headHash.Substring(0, 16))... (key $($signatures[0].keyId))"

Step "The approval certificate (PDF): the exact file, every signed decision, checked when issued"
$certificate = Save-DocsFile -User fred -Path "/api/reviews/$($review.id)/certificate" -OutFile (Join-Path $out "approval-certificate-$run.pdf")
$header = [System.Text.Encoding]::ASCII.GetString([System.IO.File]::ReadAllBytes($certificate.FullName), 0, 5)
Assert-Equal '%PDF-' $header 'certificate file type'
Show "$($certificate.Name): $($certificate.Length) bytes (open it from $out)"

Step "Tampering is caught: change a signed decision in the database (as the Postgres superuser), verify, put it back"
$target = $signatures[-1]
$tamper = "SET session_replication_role = replica; UPDATE docflow.signatures SET decision = '{0}' WHERE tenant_id = 'acme' AND seq = $($target.seq)"
$null = Invoke-Psql ($tamper -f 'REJECTED')
try {
    $broken = Invoke-Docs audrey /api/signatures/verify
    Assert-Equal $false $broken.intact 'chain after tampering'
    Assert-Equal $target.seq $broken.firstProblem.seq 'first broken link'
    Show "entry #$($target.seq) set to REJECTED with triggers off: verify says '$($broken.firstProblem.kind)' at #$($broken.firstProblem.seq)"
    Show "($($broken.firstProblem.message))"
} finally {
    $null = Invoke-Psql ($tamper -f 'APPROVED')
}
Assert-Equal $true (Invoke-Docs audrey /api/signatures/verify).intact 'chain after putting it back'
Show "put back: intact again"

Step "Retention and legal hold (alice): keep replaced versions 0 days, but the travel policy is on hold"
$null = Invoke-Docs alice "/api/folders/$($policies.id)/retention" PUT @{ keepReplacedDays = 0 }
$hold = Invoke-Docs alice /api/legal-holds POST @{ documentId = $doc.id; reason = "Audit $run" }
$held = Invoke-Docs alice /api/retention/run POST
$doc = Invoke-Docs fred "/api/documents/$($doc.id)"
Assert-Equal 0 @($doc.versions | Where-Object { $_.deletedAt }).Count 'deleted versions while on hold'
Show "policy on '$($policies.name)': 0 days; hold #$($hold.id) on '$($doc.title)': nothing of it deleted"
$null = Invoke-Docs alice "/api/legal-holds/$($hold.id)/release" POST @{ reason = 'Audit closed' }
$released = Invoke-Docs alice /api/retention/run POST
$doc = Invoke-Docs fred "/api/documents/$($doc.id)"
$deleted = @($doc.versions | Where-Object { $_.deletedAt } | ForEach-Object { "v$($_.number)" })
Assert-Equal 'v2 v1' ($deleted -join ' ') 'deleted versions after the release'
Show "released: $($released.versionsDeleted) version(s) deleted, $($released.filesRemoved) file(s) removed; v3 (current, published) stays"
$gone = Invoke-DocsRaw fred "/api/documents/$($doc.id)/versions/1/download-url"
Assert-Equal 410 $gone.Status 'downloading a deleted version'
$link = Invoke-Docs fred "/api/documents/$($copy.id)/versions/1/download-url"
$stillThere = Join-Path $out "copy-v1-$run.pdf"
Invoke-WebRequest -Uri $link.url -OutFile $stillThere -UseBasicParsing
Assert-Equal $v1.sha256 (Get-Sha256 $stillThere) 'the copy, same bytes as v1'
Show "v1: HTTP $($gone.Status) $($gone.Body.code); the copy (same bytes, stored once) still downloads"
Show "the records stay: v1 still lists its SHA-256 $($doc.versions[-1].sha256.Substring(0, 16))... and its signatures"

Step "Notifications: every email went to Mailpit (http://localhost:58026)"
$mails = Wait-Until -TimeoutSeconds 30 -What 'the review emails' -Condition {
    $found = @((Invoke-RestMethod 'http://localhost:58026/api/v1/messages?limit=200').messages |
        Where-Object { $_.Subject -like "*$title*" })
    if ($found.Count -ge 8) { return , $found }
}
foreach ($mail in ($mails | Sort-Object Created)) { Show ("{0,-18} {1}" -f $mail.To[0].Address, $mail.Subject) }

if ($SkipEscalation) {
    Step "Escalation: skipped (-SkipEscalation)"
} else {
    Step "Escalation (the background job): a step due within 1 minute, not decided in time"
    $urgent = Invoke-Docs alice /api/workflow-definitions POST @{
        key = "urgent-$run"; name = "Urgent legal check"
        steps = @(@{ name = 'Legal, every lawyer'; approvers = @{ type = 'GROUP'; value = 'legal' }; mode = 'ALL'
                     dueIn = 'PT1M'; escalateTo = @{ type = 'USER'; value = 'alice' } })
    }
    $notice = New-SamplePdf -Path (Join-Path $out "urgent-notice-$run.pdf") -Lines @('Urgent notice', "($run)")
    $urgentDoc = Send-DocsFile -User fred -Target @{ folderId = $policies.id; title = "Urgent notice $run" } -Path $notice.FullName
    $null = Invoke-Docs fred "/api/documents/$($urgentDoc.id)/reviews" POST @{ workflowKey = $urgent.key; documentVersion = $urgentDoc.version }
    Show "workflow '$($urgent.name)': every lawyer must decide within 1 minute, else alice decides. Waiting for the job..."
    $escalated = Wait-Until -TimeoutSeconds 150 -What 'the escalation job' -Condition {
        $r = (Invoke-Docs fred "/api/documents/$($urgentDoc.id)/reviews").current
        if ($r -and $r.steps[0].escalated) { return $r }
    }
    Show "escalated: $(($escalated.steps[0].tasks | ForEach-Object { "$($_.assignee) $($_.status)" }) -join ', ')"
    $task = Get-DocsTask alice $urgentDoc.id
    $null = Invoke-Docs alice "/api/tasks/$($task.taskId)/approve" POST @{ comment = 'Decided on their behalf' }
    Assert-Equal 'PUBLISHED' (Invoke-Docs fred "/api/documents/$($urgentDoc.id)").status 'urgent notice status'
    Show "alice approved alone (an escalation decision decides the step): published"
}

Step "The workflow designer's API (alice): version 2 with the steps reordered; an edit based on version 1 is refused"
$legalStep = @{ name = 'Legal'; approvers = @{ type = 'GROUP'; value = 'legal' }; mode = 'ANY' }
$directorsStep = @{ name = 'Directors'; approvers = @{ type = 'ROLE'; value = 'DIRECTOR' }; mode = 'ALL'; dueIn = 'P2D' }
$designed = Invoke-Docs alice /api/workflow-definitions POST @{ key = "contracts-$run"; name = 'Contract review'; steps = @($legalStep, $directorsStep) }
$reordered = Invoke-Docs alice "/api/workflow-definitions/$($designed.key)" PUT @{
    basedOnVersion = $designed.version; name = 'Contract review'; steps = @($directorsStep, $legalStep) }
Assert-Equal 2 $reordered.version 'version after the reorder'
Assert-Equal 'Directors' $reordered.steps[0].name 'first step of version 2'
$stale = Invoke-DocsRaw alice "/api/workflow-definitions/$($designed.key)" PUT @{
    basedOnVersion = $designed.version; name = 'Contract review'; steps = @($legalStep) }
Assert-Equal 409 $stale.Status 'an edit based on version 1'
Show "v1: $(($designed.steps | ForEach-Object { $_.name }) -join ' -> '); v2: $(($reordered.steps | ForEach-Object { $_.name }) -join ' -> ')"
Show "an edit still based on v1: HTTP $($stale.Status) $($stale.Body.code). Reviews already running keep their version."

Step "The review dashboard (audrey, AUDITOR): who has what waiting, how long approvals take"
$dashboard = Invoke-Docs audrey "/api/dashboard?days=30"
$policyStats = $dashboard.workflows | Where-Object { $_.key -eq 'policy-review' }
if (-not $policyStats -or $policyStats.approved -lt 1) { throw "Demo check failed: no approved policy review in the dashboard" }
$doraStats = $dashboard.approvers | Where-Object { $_.assignee -eq 'dora' }
if (-not $doraStats -or $doraStats.decided -lt 2) { throw "Demo check failed: dora's decisions are missing from the dashboard" }
function Format-Hours($hours) {
    if ($null -eq $hours) { return '-' }
    if ($hours -lt (2 / 60)) { return ('{0:N0} s' -f ($hours * 3600)) }   # the demo's reviews take seconds
    if ($hours -lt 2) { return ('{0:N0} min' -f ($hours * 60)) }
    return ('{0:N1} h' -f $hours)
}
Show ("now: {0} open task(s), {1} overdue, {2} review(s) running" -f `
    $dashboard.totals.openTasks, $dashboard.totals.overdueTasks, $dashboard.totals.reviewsInProgress)
Show ("last 30 days: {0} review(s) finished, {1} from submission to approval on average" -f `
    $dashboard.totals.reviewsFinished, (Format-Hours $dashboard.totals.averageApprovalHours))
Show ("policy-review: {0} approved, {1} rejected, {2} running; median to approval {3}" -f `
    $policyStats.approved, $policyStats.rejected, $policyStats.inProgress, (Format-Hours $policyStats.medianApprovalHours))
Show ("dora: {0} decisions ({1} approved, {2} rejected), median {3} each" -f `
    $doraStats.decided, $doraStats.approved, $doraStats.rejected, (Format-Hours $doraStats.medianHours))
foreach ($waiting in ($dashboard.openTasks | Select-Object -First 4)) {
    Show ("waiting on {0,-7} {1} open, {2} overdue" -f $waiting.assignee, $waiting.open, $waiting.overdue)
}

Step "Files stored before virus scanning existed: the background job scans each once (audrey)"
$scans = Wait-Until -TimeoutSeconds 240 -What 'the background scan of older files' -Condition {
    $summary = Invoke-Docs audrey /api/scans
    if ([int]$summary.files.PENDING -eq 0) { return $summary }
}
Show "files: $([int]$scans.files.CLEAN) clean, $([int]$scans.files.PENDING) waiting, $([int]$scans.files.INFECTED) quarantined"

Step "Rebuild the search index from Postgres (alice, ADMIN): searches keep working throughout"
$before = Invoke-Docs alice /api/search/index
$rebuilt = Invoke-Docs alice /api/search/index/rebuild POST
$after = Invoke-Docs alice /api/search/index
Assert-Equal $rebuilt.index $after.index 'index after the rebuild'
Assert-Equal 3 (Search-Docs dora $query).total "dora's results after the rebuild"
Show "$($before.index) -> $($rebuilt.index): $($rebuilt.documents) documents in $($rebuilt.tookMillis) ms (the old index is deleted)"
Show "index $($after.documentsInIndex) / database $($after.documentsInDatabase) documents; files read: $($after.texts.DONE) with text, $($after.texts.EMPTY) without, $($after.texts.FAILED) unreadable"

Step "The audit trail (audrey, AUDITOR, no folder access at all): append-only, newest first"
$events = @(Invoke-Docs audrey "/api/audit?limit=200" | Where-Object { $_.documentId -eq $doc.id })
Assert-Equal 'VERSION_FILE_DELETED' $events[0].action 'newest audit event'
foreach ($expected in 'LEGAL_HOLD_RELEASED', 'LEGAL_HOLD_PLACED', 'CERTIFICATE_ISSUED', 'REVIEW_APPROVED') {
    if (-not ($events | Where-Object { $_.action -eq $expected })) { throw "Demo check failed: no $expected event" }
}
foreach ($event in ($events | Select-Object -First 16)) {
    Show ("{0:HH:mm:ss}  {1,-7} {2}" -f ([DateTime]$event.occurredAt).ToLocalTime(), $event.actor, $event.action)
}

Write-Host ""
Write-Host "Demo passed. Open http://localhost:5980 and sign in as fred, liam, dora or alice (password: DEMO_USER_PASSWORD in .env)." -ForegroundColor Green
Write-Host "Files in $out" -ForegroundColor Green
