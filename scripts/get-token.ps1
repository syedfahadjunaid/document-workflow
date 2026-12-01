<#
.SYNOPSIS
    Prints an access token for a demo user, e.g. to paste into Swagger UI's "Authorize" dialog
    (http://localhost:8980/swagger-ui.html). Tokens are valid for 5 minutes.

.EXAMPLE
    .\scripts\get-token.ps1 fred
    .\scripts\get-token.ps1 fred | Set-Clipboard
#>
[CmdletBinding()]
param([Parameter(Mandatory)][ValidateSet('alice', 'fred', 'liam', 'lena', 'dora', 'audrey', 'gary', 'gwen')][string]$User)

$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'lib.ps1')
Get-DocsToken $User
