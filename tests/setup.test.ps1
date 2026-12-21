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
function az {
    $global:LASTEXITCODE = 0
    $command = $args -join ' '
    $calls.Add($command)
    switch -Wildcard ($command) {
        'account get-access-token *' { $global:LASTEXITCODE = 1 }
        'account show *' { @{ id = 'dddddddd-dddd-dddd-dddd-dddddddddddd'; tenantId = $tenant } | ConvertTo-Json }
        'storage account show *' { @{ id = $id; primaryEndpoints = @{ blob = 'https://example.blob.core.windows.net/' } } | ConvertTo-Json }
        'ad app create *' { @{ appId = $client } | ConvertTo-Json }
    }
}
try {
    & "$PSScriptRoot\..\setup.ps1" -ResourceId $id
    if (!($calls -like 'login *') -or !($calls -like 'ad app create *--public-client-redirect-uris dev.mobile.relay://auth *') -or
        !($calls -like 'account set --subscription dddddddd-dddd-dddd-dddd-dddddddddddd *') -or
        !($calls -like 'storage container create *--auth-mode login --public-access off *') -or
        !($calls -like "*install.mjs setup https://example.blob.core.windows.net/copilot-mobile-* $tenant $client") -or
        $calls[-1] -notlike '*install.mjs start --pair') { throw 'Resource ID setup failed' }
    $calls.Clear()
    & "$PSScriptRoot\..\setup.ps1" -ResourceId $id -ClientId $client -Rotate
    if (($calls -like 'ad app *') -or !($calls -like '*install.mjs rotate *')) { throw 'Existing app was not reused' }
} finally {
    $env:USERPROFILE = $oldProfile
}
