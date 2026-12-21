$ErrorActionPreference = 'Stop'
$oldProfile = $env:USERPROFILE
$env:USERPROFILE = Join-Path $env:TEMP ([guid]::NewGuid().ToString())
$id = '/subscriptions/aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa/resourceGroups/rg/providers/Microsoft.Storage/storageAccounts/example'
$tenant = 'bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb'
$client = 'cccccccc-cccc-cccc-cccc-cccccccccccc'
$calls = [Collections.Generic.List[string]]::new()
function npm.cmd { $global:LASTEXITCODE = 0 }
function node { $calls.Add($args -join ' '); $global:LASTEXITCODE = 0 }
function Read-Host { return '' }
function Invoke-WebRequest {
    param([switch]$UseBasicParsing, $TimeoutSec, $MaximumRedirection, $Uri)
    $calls.Add("ARM $Uri")
    $response = [System.Net.Http.HttpResponseMessage]::new([System.Net.HttpStatusCode]::Unauthorized)
    $response.Headers.Add('WWW-Authenticate', "Bearer authorization_uri=`"https://login.windows.net/$tenant`"")
    $errorResponse = [Exception]::new('Unauthorized')
    $errorResponse | Add-Member NoteProperty Response $response
    throw $errorResponse
}
function az {
    $global:LASTEXITCODE = 0
    $command = $args -join ' '
    $calls.Add($command)
    switch -Wildcard ($command) {
        'account get-access-token *' { if (!$cached -and ($denyAccess -or !($calls -like 'login *'))) { $global:LASTEXITCODE = 1 } }
        'account show *' { @{ id = 'dddddddd-dddd-dddd-dddd-dddddddddddd'; tenantId = $tenant } | ConvertTo-Json }
        'storage account show *' { @{ id = $id; primaryEndpoints = @{ blob = 'https://example.blob.core.windows.net/' } } | ConvertTo-Json }
        'ad app create *' { @{ appId = $client } | ConvertTo-Json }
    }
}
try {
    & "$PSScriptRoot\..\setup.ps1" -ResourceId $id
    if (!($calls -like 'ARM https://management.azure.com/subscriptions/aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa?api-version=*') -or
        !($calls -like "login --tenant $tenant *") -or !($calls -like 'ad app create *--public-client-redirect-uris dev.mobile.relay://auth *') -or
        !($calls -like 'account set --subscription dddddddd-dddd-dddd-dddd-dddddddddddd *') -or
        !($calls -like 'storage container create *--auth-mode login --public-access off *') -or
        !($calls -like "*install.mjs setup https://example.blob.core.windows.net/copilot-mobile-* $tenant $client") -or
        $calls[-1] -notlike '*install.mjs start --pair') { throw 'Resource ID setup failed' }
    $calls.Clear()
    $cached = $true
    & "$PSScriptRoot\..\setup.ps1" -ResourceId $id -ClientId $client -Rotate
    if (($calls -like 'ARM *') -or ($calls -like 'login *') -or ($calls -like 'ad app *') -or !($calls -like '*install.mjs rotate *')) { throw 'Existing login and app were not reused' }
    $calls.Clear()
    $cached = $false
    $denyAccess = $true
    try {
        & "$PSScriptRoot\..\setup.ps1" -ResourceId $id -TenantId $tenant
        throw 'Unexpected success without subscription access'
    } catch {
        if ($_.Exception.Message -notlike 'Cannot access Storage for subscription *') { throw }
    }
    if (($calls -like 'ARM *') -or ($calls -like 'ad app *') -or ($calls -like 'storage container *')) { throw 'Unexpected lookup or provisioning' }
} finally {
    $env:USERPROFILE = $oldProfile
}
