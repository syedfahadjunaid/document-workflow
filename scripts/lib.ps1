<#
.SYNOPSIS
    Helpers for the demo scripts. Dot-source it:  . .\scripts\lib.ps1

.DESCRIPTION
    Get-DocsToken     a demo user's access token (dev-only "docflow-cli" client, password grant)
    Invoke-Docs       calls the API (http://localhost:8980) as a demo user; throws on errors
    Invoke-DocsRaw    the same, but returns @{ Status; Body } instead of throwing (to show errors)
    Send-DocsFile     uploads a file the way the web app does: start, PUT to the signed URL, complete
    New-SamplePdf     writes a small, valid one-page PDF with the given lines of text
    Get-DocsTask      a user's open review task on a document (or $null)
    Wait-Until        polls a condition (async work: notifications, the escalation job, indexing)
    Search-Docs       full-text search as a demo user
    Format-Segments   a highlighted title or snippet as text, the matches in [brackets]
    Save-DocsFile     downloads an API response (e.g. a certificate PDF) to a file, as a demo user
    Invoke-Psql       runs SQL in the stack's Postgres as its superuser (for showing tamper detection)

    Written for Windows PowerShell 5.1. The demo password is read from .env and never printed.
#>

$script:DocsRoot = Split-Path -Parent $PSScriptRoot
$script:ApiBase = 'http://localhost:8980'
$script:TokenUrl = 'http://localhost:8981/realms/docflow/protocol/openid-connect/token'
$script:TokenCache = @{}
$script:DemoUsers = 'alice', 'fred', 'liam', 'lena', 'dora', 'audrey', 'gary', 'gwen'
# Windows PowerShell 5.1 (.NET Framework) sends "Expect: 100-continue" before every request body
# and waits for an answer; plain requests are simpler for the store behind nginx.
[System.Net.ServicePointManager]::Expect100Continue = $false

function Get-DemoPassword {
    $envFile = Join-Path $script:DocsRoot '.env'
    if (-not (Test-Path $envFile)) { throw ".env not found: run .\scripts\init-env.ps1 first" }
    $line = Get-Content $envFile | Where-Object { $_ -match '^DEMO_USER_PASSWORD=' } | Select-Object -First 1
    if (-not $line) { throw "DEMO_USER_PASSWORD missing from .env" }
    return $line.Substring('DEMO_USER_PASSWORD='.Length)
}

function Get-DocsToken {
    param([Parameter(Mandatory)][string]$User)
    if ($script:DemoUsers -notcontains $User) { throw "Unknown demo user '$User' (one of: $($script:DemoUsers -join ', '))" }
    $cached = $script:TokenCache[$User]
    if ($cached -and $cached.Expires -gt (Get-Date)) { return $cached.Token }
    $response = Invoke-RestMethod -Method Post -Uri $script:TokenUrl -Body @{
        grant_type = 'password'
        client_id  = 'docflow-cli'
        username   = $User
        password   = (Get-DemoPassword)
        scope      = 'openid'
    }
    # Tokens live 5 minutes; refresh a little early.
    $script:TokenCache[$User] = @{ Token = $response.access_token; Expires = (Get-Date).AddSeconds(240) }
    return $response.access_token
}

function New-DocsRequest {
    param([string]$User, [string]$Path, [string]$Method, $Body)
    $params = @{
        Method  = $Method
        Uri     = "$script:ApiBase$Path"
        Headers = @{ Authorization = "Bearer $(Get-DocsToken $User)" }
    }
    if ($Method -ne 'GET') {
        # PowerShell 5.1 sends a form content type when a POST has no body, so always send JSON.
        if ($null -eq $Body) { $Body = @{} }
        $params.Body = [System.Text.Encoding]::UTF8.GetBytes(($Body | ConvertTo-Json -Depth 10))
        $params.ContentType = 'application/json; charset=utf-8'
    }
    return $params
}

function Invoke-Docs {
    param(
        [Parameter(Mandatory)][string]$User,
        [Parameter(Mandatory)][string]$Path,
        [ValidateSet('GET', 'POST', 'PUT')][string]$Method = 'GET',
        $Body
    )
    $params = New-DocsRequest -User $User -Path $Path -Method $Method -Body $Body
    # PowerShell 5.1 passes a JSON array down the pipeline as ONE object; ForEach-Object
    # unrolls it, so callers can filter the items (and wrap the result in @() for a list).
    return Invoke-RestMethod @params | ForEach-Object { $_ }
}

function Invoke-DocsRaw {
    param(
        [Parameter(Mandatory)][string]$User,
        [Parameter(Mandatory)][string]$Path,
        [ValidateSet('GET', 'POST', 'PUT')][string]$Method = 'GET',
        $Body
    )
    $params = New-DocsRequest -User $User -Path $Path -Method $Method -Body $Body
    return Invoke-HttpRaw $params
}

<# Runs Invoke-WebRequest and returns @{ Status; Body } whatever the status (Body parsed as JSON when it is). #>
function Invoke-HttpRaw([hashtable]$params) {
    try {
        $response = Invoke-WebRequest @params -UseBasicParsing
        $body = $null
        if ($response.Content) { try { $body = $response.Content | ConvertFrom-Json } catch { $body = $response.Content } }
        return @{ Status = [int]$response.StatusCode; Body = $body }
    } catch {
        # PowerShell 7 (HttpResponseException) puts the error body in ErrorDetails; Windows
        # PowerShell 5.1 (WebException) leaves that empty, but its response stream can be rewound.
        $errorResponse = $_.Exception.Response
        if ($null -eq $errorResponse) { throw }
        $text = $null
        if ($_.ErrorDetails -and $_.ErrorDetails.Message) {
            $text = $_.ErrorDetails.Message
        } elseif ($errorResponse -is [System.Net.HttpWebResponse]) {
            $stream = $errorResponse.GetResponseStream()
            if ($stream.CanSeek) { $stream.Position = 0 }
            $text = (New-Object System.IO.StreamReader($stream)).ReadToEnd()
        }
        $body = $null
        if ($text) { try { $body = $text | ConvertFrom-Json } catch { $body = $text } }
        return @{ Status = [int]$errorResponse.StatusCode; Body = $body }
    }
}

function Get-Sha256([string]$Path) {
    return (Get-FileHash -Algorithm SHA256 -LiteralPath $Path).Hash.ToLowerInvariant()
}

function Get-BytesSha256([byte[]]$Bytes) {
    $hash = [System.Security.Cryptography.SHA256]::Create().ComputeHash($Bytes)
    return (($hash | ForEach-Object { $_.ToString('x2') }) -join '')
}

<#
    Step 1 of an upload: describe the file, get a signed URL (or "already stored").
    $Target: @{ folderId; title } for a new document, @{ documentId; basedOnVersion } for a new version.
    The file is -Path on disk, or -Bytes in memory with a -FileName (for what must never touch the disk).
#>
function Start-DocsUpload {
    param([Parameter(Mandatory)][string]$User, [Parameter(Mandatory)][hashtable]$Target,
        [string]$Path, [byte[]]$Bytes, [string]$FileName, [string]$MimeType = 'application/pdf', [string]$Comment)
    $body = @{} + $Target
    if ($null -ne $Bytes) {
        $body.fileName = $FileName
        $body.sizeBytes = $Bytes.Length
        $body.sha256 = Get-BytesSha256 $Bytes
    } else {
        $file = Get-Item -LiteralPath $Path
        $body.fileName = $file.Name
        $body.sizeBytes = $file.Length
        $body.sha256 = Get-Sha256 $Path
    }
    $body.mimeType = $MimeType
    if ($Comment) { $body.comment = $Comment }
    return Invoke-Docs $User /api/uploads POST $body
}

<# Step 2: PUT the bytes (-Path, or -Bytes from memory) straight to object storage, with the signed headers. Returns the HTTP status. #>
function Send-DocsBytes {
    param([Parameter(Mandatory)]$Started, [string]$Path, [byte[]]$Bytes, [string]$MimeType = 'application/pdf')
    $headers = @{}
    foreach ($property in $Started.uploadHeaders.PSObject.Properties) {
        # Host and Content-Length are set by the HTTP client itself.
        if ($property.Name -notin @('host', 'content-length')) { $headers[$property.Name] = [string]$property.Value }
    }
    $request = @{ Method = 'Put'; Uri = $Started.uploadUrl; Headers = $headers; ContentType = $MimeType }
    if ($null -ne $Bytes) { $request.Body = $Bytes } else { $request.InFile = $Path }
    $result = Invoke-HttpRaw $request
    return $result.Status
}

<# Start, PUT (unless the content is already stored), complete: returns the document. #>
function Send-DocsFile {
    param([Parameter(Mandatory)][string]$User, [Parameter(Mandatory)][hashtable]$Target,
        [Parameter(Mandatory)][string]$Path, [string]$MimeType = 'application/pdf', [string]$Comment)
    $started = Start-DocsUpload -User $User -Target $Target -Path $Path -MimeType $MimeType -Comment $Comment
    if (-not $started.alreadyStored) {
        $status = Send-DocsBytes -Started $started -Path $Path -MimeType $MimeType
        if ($status -ne 200) { throw "Upload to storage failed with HTTP $status" }
    }
    return Invoke-Docs $User "/api/uploads/$($started.uploadId)/complete" POST
}

<#
    A minimal, valid one-page PDF (Helvetica text), built by hand: header, five objects, a
    cross-reference table with exact byte offsets, and a trailer. Good enough for any PDF reader
    (and for text extraction in milestone 3).
#>
function New-SamplePdf {
    param([Parameter(Mandatory)][string]$Path, [Parameter(Mandatory)][string[]]$Lines)
    $escape = { param($s) $s.Replace('\', '\\').Replace('(', '\(').Replace(')', '\)') }
    $content = "BT /F1 18 Tf 72 760 Td ($(& $escape $Lines[0])) Tj /F1 11 Tf"
    foreach ($line in ($Lines | Select-Object -Skip 1)) { $content += " 0 -22 Td ($(& $escape $line)) Tj" }
    $content += " ET"
    $objects = @(
        '<< /Type /Catalog /Pages 2 0 R >>',
        '<< /Type /Pages /Kids [3 0 R] /Count 1 >>',
        '<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] /Contents 4 0 R /Resources << /Font << /F1 5 0 R >> >> >>',
        "<< /Length $($content.Length) >>`nstream`n$content`nendstream",
        '<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>'
    )
    $pdf = "%PDF-1.4`n"
    $offsets = @()
    for ($i = 0; $i -lt $objects.Count; $i++) {
        $offsets += $pdf.Length
        $pdf += "$($i + 1) 0 obj`n$($objects[$i])`nendobj`n"
    }
    $xref = $pdf.Length
    $pdf += "xref`n0 $($objects.Count + 1)`n0000000000 65535 f `n"
    foreach ($offset in $offsets) { $pdf += ('{0:D10} 00000 n ' -f $offset) + "`n" }
    $pdf += "trailer`n<< /Size $($objects.Count + 1) /Root 1 0 R >>`nstartxref`n$xref`n%%EOF`n"
    $directory = Split-Path -Parent $Path
    if (-not (Test-Path $directory)) { New-Item -ItemType Directory -Path $directory | Out-Null }
    [System.IO.File]::WriteAllBytes($Path, [System.Text.Encoding]::ASCII.GetBytes($pdf))
    return Get-Item -LiteralPath $Path
}

<# A user's open review task on a document, or $null. #>
function Get-DocsTask {
    param([Parameter(Mandatory)][string]$User, [Parameter(Mandatory)][long]$DocumentId)
    return @(Invoke-Docs $User /api/tasks) | Where-Object { $_.documentId -eq $DocumentId } | Select-Object -First 1
}

function Wait-Until {
    param([Parameter(Mandatory)][scriptblock]$Condition, [int]$TimeoutSeconds = 30, [string]$What = 'condition')
    $deadline = (Get-Date).AddSeconds($TimeoutSeconds)
    while ((Get-Date) -lt $deadline) {
        $value = & $Condition
        if ($value) { return $value }
        Start-Sleep -Milliseconds 500
    }
    throw "Timed out after $TimeoutSeconds s waiting for $What"
}

<# Full-text search as a demo user (GET /api/search): titles, file names and the files' text. #>
function Search-Docs {
    param([Parameter(Mandatory)][string]$User, [Parameter(Mandatory)][string]$Query, [string]$Status)
    $path = "/api/search?q=$([uri]::EscapeDataString($Query))"
    if ($Status) { $path += "&status=$Status" }
    return Invoke-Docs $User $path
}

<# A highlighted title or snippet (segments from the search API) as text, the matches in [brackets]. #>
function Format-Segments($Segments) {
    $text = (@($Segments) | ForEach-Object { if ($_.match) { "[$($_.text)]" } else { $_.text } }) -join ''
    return ($text -replace '\s+', ' ').Trim()   # one line: PDFs put line breaks everywhere
}

<# Downloads what an API path returns (a PDF, say) to a file, as a demo user; returns the file. #>
function Save-DocsFile {
    param([Parameter(Mandatory)][string]$User, [Parameter(Mandatory)][string]$Path, [Parameter(Mandatory)][string]$OutFile)
    Invoke-WebRequest -UseBasicParsing -Uri "$script:ApiBase$Path" -Headers @{ Authorization = "Bearer $(Get-DocsToken $User)" } `
        -OutFile $OutFile
    return Get-Item -LiteralPath $OutFile
}

<#
    Runs SQL in the stack's database as the Postgres superuser (docker compose exec, so no password
    leaves the container). Only the demo uses it, to play an attacker with full database access.
#>
function Invoke-Psql([string]$Sql) {
    $output = docker compose --project-directory $script:DocsRoot exec -T postgres psql -U postgres -d docflow -v ON_ERROR_STOP=1 -q -t -A -c $Sql
    if ($LASTEXITCODE -ne 0) { throw "psql failed: $output" }
    return $output
}
