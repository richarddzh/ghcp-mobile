param(
    [string]$ResourceId,
    [guid]$ClientId,
    [guid]$TenantId,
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

function Get-SubscriptionTenant {
    # ARM's unauthenticated challenge identifies the subscription's sign-in tenant.
    try {
        Invoke-WebRequest -UseBasicParsing -TimeoutSec 15 -MaximumRedirection 0 `
            -Uri "https://management.azure.com/subscriptions/$subscription`?api-version=2022-12-01" | Out-Null
    } catch {
        $response = $_.Exception.Response
        if ($response -and [int]$response.StatusCode -eq 401) {
            $challenge = $response.Headers.GetValues('WWW-Authenticate') -join ' '
            if ($challenge -match 'authorization_uri="https://login\.(?:windows\.net|microsoftonline\.com)/([0-9a-f-]{36})/?"') {
                return [guid]$Matches[1]
            }
        } else {
            Write-Warning "Azure tenant lookup failed: $($_.Exception.Message)"
        }
    }
    throw 'Cannot identify the subscription tenant. Retry setup.ps1 -TenantId <directory GUID> from Azure Portal > Subscriptions.'
}

Push-Location $PSScriptRoot
try {
    Get-Command az,node,npm.cmd -ErrorAction Stop | Out-Null
    npm.cmd ci --prefix desktop --ignore-scripts --no-audit --no-fund
    if ($LASTEXITCODE) { throw 'Desktop dependency installation failed' }
    az account get-access-token --subscription $subscription --resource https://storage.azure.com/ --output none --only-show-errors 2>$null
    if ($LASTEXITCODE) {
        if (!$TenantId) { $TenantId = Get-SubscriptionTenant }
        Write-Host "Sign in to tenant $TenantId with an account that can access subscription $subscription. Complete MFA if prompted."
        az login --tenant $TenantId --output none
        if ($LASTEXITCODE) {
            throw "Azure login failed. Complete MFA with az login --tenant $TenantId --use-device-code, then rerun setup.ps1."
        }
        az account get-access-token --subscription $subscription --resource https://storage.azure.com/ --output none --only-show-errors
        if ($LASTEXITCODE) { throw "Cannot access Storage for subscription $subscription. Check account access and run az login --tenant $TenantId --scope https://storage.azure.com/.default" }
    }
    $tenant = (Invoke-Azure account show --subscription $subscription).tenantId
    if (!$tenant) { throw 'Subscription tenant not found' }
    $resource = Invoke-Azure storage account show --ids $ResourceId
    if ($resource.id -ne $ResourceId -or $resource.primaryEndpoints.blob -ne "https://$account.blob.core.windows.net/") {
        throw 'Resource ID mismatch or unsupported Blob endpoint. Use a standard public Azure endpoint.'
    }
    if (!$ClientId) {
        $name = "Copilot Mobile Relay - $account"
        $redirect = 'dev.mobile.relay://auth'
        $original = (Invoke-Azure account show).id
        try {
            Invoke-Azure account set --subscription $subscription
            try {
                $apps = @(Invoke-Azure ad app list --filter "displayName eq '$name'" --all)
            } catch {
                throw "Cannot look up '$name' in $tenant. Retry with -ClientId <verified Android client ID>. $($_.Exception.Message)"
            }
            if ($apps.Count) {
                $compatible = @($apps | Where-Object {
                    $_.displayName -eq $name -and $_.signInAudience -eq 'AzureADMyOrg' -and
                    $_.publicClient.redirectUris -ccontains $redirect
                })
                if ($compatible.Count -ne 1) {
                    throw "Found $($compatible.Count) compatible registrations named '$name' in $tenant. Verify the app and rerun with -ClientId <Android client ID>."
                }
                $ClientId = [guid]$compatible[0].appId
                Write-Host "Reusing '$name' in $tenant (Android client ID: $ClientId)"
            } else {
                Write-Host "No '$name' found in $tenant. Registration creates a single-tenant Android public client without a secret or role assignment."
                $answer = Read-Host 'Press Enter to register, or paste an existing Android client ID (Ctrl+C to cancel)'
                if ($answer) {
                    $ClientId = [guid]$answer
                } else {
                    $app = Invoke-Azure ad app create --display-name $name `
                        --sign-in-audience AzureADMyOrg --public-client-redirect-uris $redirect
                    $ClientId = [guid]$app.appId
                    Write-Host "Android client ID: $ClientId"
                }
            }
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
