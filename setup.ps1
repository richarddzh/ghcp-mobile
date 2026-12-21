param(
    [string]$ResourceId,
    [guid]$ClientId,
    [switch]$Rotate
)
$ErrorActionPreference = 'Stop'
if (!$ResourceId) { $ResourceId = Read-Host 'Azure Storage account resource ID' }
$ResourceId = $ResourceId.Trim().TrimEnd('/')
if ($ResourceId -notmatch '^/subscriptions/([0-9a-f-]{36})/resourceGroups/([\w.()-]+)/providers/Microsoft\.Storage/storageAccounts/([a-z0-9]{3,24})$') {
    throw 'Paste the full Storage account Resource ID from Azure Portal > Properties.'
}
$subscription = ([guid]$Matches[1]).ToString()
$account = $Matches[3].ToLowerInvariant()
$config = Join-Path $env:USERPROFILE '.copilot\mobile-relay\config.json'
if ((Test-Path -LiteralPath $config) -and !$Rotate) {
    throw 'Already configured. Use start, or run setup.ps1 -Rotate to replace the pairing.'
}

function Invoke-Azure {
    $result = & az @args --only-show-errors --output json
    if ($LASTEXITCODE) { throw "Azure CLI failed: $($args[0]) $($args[1]). Check login and permissions." }
    if ($result) { $result | ConvertFrom-Json }
}

Push-Location $PSScriptRoot
try {
    Get-Command az,node,npm.cmd -ErrorAction Stop | Out-Null
    npm.cmd ci --prefix desktop --ignore-scripts --no-audit --no-fund
    if ($LASTEXITCODE) { throw 'Desktop dependency installation failed' }
    az account get-access-token --subscription $subscription --resource https://storage.azure.com/ --output none --only-show-errors
    if ($LASTEXITCODE) {
        az login --output none
        if ($LASTEXITCODE) { throw 'Azure login failed' }
    }
    $tenant = (Invoke-Azure account show --subscription $subscription).tenantId
    if (!$tenant) { throw 'Subscription tenant not found' }
    $resource = Invoke-Azure storage account show --ids $ResourceId
    if ($resource.id -ne $ResourceId -or $resource.primaryEndpoints.blob -ne "https://$account.blob.core.windows.net/") {
        throw 'Resource ID mismatch or unsupported Blob endpoint. Use a standard public Azure endpoint.'
    }
    if (!$ClientId) {
        Write-Host "Register a single-tenant Android public client in $tenant (no client secret or role assignment)."
        $answer = Read-Host 'Press Enter to register, or paste an existing Android client ID (Ctrl+C to cancel)'
        if ($answer) { $ClientId = [guid]$answer }
    }
    if (!$ClientId) {
        $original = (Invoke-Azure account show).id
        try {
            Invoke-Azure account set --subscription $subscription
            $app = Invoke-Azure ad app create --display-name "Copilot Mobile Relay - $account" `
                --sign-in-audience AzureADMyOrg --public-client-redirect-uris 'dev.mobile.relay://auth'
            $ClientId = [guid]$app.appId
            Write-Host "Android client ID: $ClientId (reuse with -ClientId if setup is interrupted)"
        } finally {
            Invoke-Azure account set --subscription $original
        }
    }
    $container = 'copilot-mobile-' + [guid]::NewGuid().ToString('N').Substring(0,12)
    Invoke-Azure storage container create --name $container --account-name $account --subscription $subscription `
        --auth-mode login --public-access off --fail-on-exist | Out-Null
    $url = "https://$account.blob.core.windows.net/$container"
    Write-Host "Private container: $url"
    $action = if ($Rotate) { 'rotate' } else { 'setup' }
    node .\desktop\install.mjs $action $url $tenant $ClientId
    if ($LASTEXITCODE) { throw 'Relay setup failed. Check the Azure login and Blob data role.' }
    Write-Host "Tenant: $tenant    Android client ID: $ClientId"
    Write-Host 'Restart Copilot App and open a local session. Scan only after Connected runtimes appears.'
    node .\desktop\install.mjs start --pair
    if ($LASTEXITCODE) { throw 'Relay stopped unexpectedly' }
} finally {
    Pop-Location
}
