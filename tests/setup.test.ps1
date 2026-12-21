$ErrorActionPreference = 'Stop'
$oldProfile = $env:USERPROFILE
$env:USERPROFILE = Join-Path $env:TEMP ([guid]::NewGuid().ToString())
$id = '/subscriptions/aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa/resourceGroups/rg/providers/Microsoft.Storage/storageAccounts/example'
$tenant = 'bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb'
$client = 'cccccccc-cccc-cccc-cccc-cccccccccccc'
$calls = [Collections.Generic.List[string]]::new()
function npm.cmd { $global:LASTEXITCODE = 0 }
function node { $calls.Add($args -join ' '); $global:LASTEXITCODE = 0 }
function Read-Host { $calls.Add('prompt'); return '' }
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
        'ad app list *' {
            if ($lookupFailed) { $global:LASTEXITCODE = 1 }
            else { ConvertTo-Json -InputObject $registrations -Depth 5 }
        }
        'ad app create *' { @{ appId = $client } | ConvertTo-Json }
    }
}
try {
    $registrations = @()
    & "$PSScriptRoot\..\setup.ps1" -ResourceId $id
    if (!($calls -like 'ARM https://management.azure.com/subscriptions/aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa?api-version=*') -or
        !($calls -like "login --tenant $tenant *") -or !($calls -like 'ad app create *--public-client-redirect-uris dev.mobile.relay://auth *') -or
        !($calls -like 'account set --subscription dddddddd-dddd-dddd-dddd-dddddddddddd *') -or
        !($calls -like 'storage container create *--auth-mode login --public-access off *') -or
        !($calls -like "*install.mjs setup https://example.blob.core.windows.net/copilot-mobile-* $tenant $client") -or
        $calls[-1] -notlike '*install.mjs start --pair') { throw 'Resource ID setup failed' }
    $calls.Clear()
    $cached = $true
    $registration = @{ displayName = 'Copilot Mobile Relay - example'; appId = $client
        signInAudience = 'AzureADMyOrg'; publicClient = @{ redirectUris = @('dev.mobile.relay://auth') } }
    $registrations = @($registration)
    & "$PSScriptRoot\..\setup.ps1" -ResourceId $id
    if (!($calls -like "ad app list --filter displayName eq 'Copilot Mobile Relay - example' --all *") -or
        ($calls -like 'ad app create *') -or ($calls -contains 'prompt') -or
        !($calls -like "*install.mjs setup https://example.blob.core.windows.net/copilot-mobile-* $tenant $client")) {
        throw 'Existing registration was not automatically reused'
    }
    foreach ($case in 'duplicate', 'wrong redirect', 'wrong audience', 'lookup failure') {
        $calls.Clear()
        $lookupFailed = $case -eq 'lookup failure'
        $registrations = @($registration.Clone())
        if ($case -eq 'duplicate') { $registrations += $registration }
        if ($case -eq 'wrong redirect') { $registrations[0].publicClient = @{ redirectUris = @('other://auth') } }
        if ($case -eq 'wrong audience') { $registrations[0].signInAudience = 'AzureADMultipleOrgs' }
        try {
            & "$PSScriptRoot\..\setup.ps1" -ResourceId $id
            throw "Unexpected success: $case"
        } catch {
            if ($_.Exception.Message -notlike '*-ClientId*') { throw }
        }
        if (($calls -like 'ad app create *') -or ($calls -like 'storage container *') -or
            $calls[-1] -notlike 'account set --subscription dddddddd-dddd-dddd-dddd-dddddddddddd *') { throw "Unsafe setup: $case" }
    }
    $calls.Clear()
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
