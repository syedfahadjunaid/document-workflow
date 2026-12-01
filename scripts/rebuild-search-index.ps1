<#
.SYNOPSIS
    Rebuilds the search index from Postgres, per tenant: the "index rebuild" command.

.DESCRIPTION
    For each tenant admin given (by default alice for Acme and gary for Globex), asks the API to
    rebuild that tenant's index: a new OpenSearch index is filled with every document straight from
    Postgres (current state and extracted text), the search alias moves over in one atomic step, and
    the old index is deleted. Searches keep answering from the old index until then.

    When you need it: after changing the index mapping (services/docs-api/src/main/resources/search/
    document-index.json), or whenever the index is suspect. (If the index is simply gone, the API
    notices and refills it by itself.) The rebuild is audited (SEARCH_INDEX_REBUILT).

    Runs against the running stack (docker compose up -d first). Passwords come from .env.

.EXAMPLE
    .\scripts\rebuild-search-index.ps1
.EXAMPLE
    .\scripts\rebuild-search-index.ps1 -User alice
#>
[CmdletBinding()]
param([string[]]$User = @('alice', 'gary'))

$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'lib.ps1')

foreach ($admin in $User) {
    $before = Invoke-Docs $admin /api/search/index
    Write-Host "$admin's tenant: index $($before.index) ($($before.documentsInIndex) of $($before.documentsInDatabase) documents, $($before.queued) queued)"
    $result = Invoke-Docs $admin /api/search/index/rebuild POST
    $after = Invoke-Docs $admin /api/search/index
    Write-Host "  rebuilt as $($result.index): $($result.documents) documents in $($result.tookMillis) ms" -ForegroundColor Green
    Write-Host "  now $($after.documentsInIndex) of $($after.documentsInDatabase) documents indexed, $($after.queued) queued"
}
