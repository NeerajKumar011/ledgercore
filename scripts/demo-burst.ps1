# LedgerCore Demo Burst Script (PowerShell 5.1 compatible)
# Triggers normal, VELOCITY (>4 transfers per 60s), and HIGH_VALUE (>1,000,000 minor units) events for SentinelPay.
#
# Prerequisites:
#   - LedgerCore running on $BaseUrl (default http://127.0.0.1:8081)
#   - ADMIN_EMAIL and ADMIN_PASSWORD set in environment variables (never hard-coded, never reads .env)
#
# Rate-limit note:
#   RateLimitingFilter limits /auth/register to 5/min and /auth/login to 10/min per IP.
#   This script performs 2 registrations and 3 logins (within limits).
#   If you run this script more than twice within 60 seconds, /auth/register will return 429 Too Many Requests.

param(
    [string]$BaseUrl = "http://127.0.0.1:8081"
)

$ErrorActionPreference = "Stop"

if ([string]::IsNullOrWhiteSpace($env:ADMIN_EMAIL) -or [string]::IsNullOrWhiteSpace($env:ADMIN_PASSWORD)) {
    Write-Error "ADMIN_EMAIL and ADMIN_PASSWORD environment variables must be set in this shell before running demo-burst.ps1."
    exit 1
}

function Invoke-Api {
    param(
        [string]$Method,
        [string]$Path,
        [object]$Body = $null,
        [string]$Token = $null,
        [string]$IdempotencyKey = $null
    )

    $headers = @{ "Accept" = "application/json" }
    if ($Token) {
        $headers["Authorization"] = "Bearer $Token"
    }
    if ($IdempotencyKey) {
        $headers["Idempotency-Key"] = $IdempotencyKey
    }

    $jsonBody = $null
    if ($null -ne $Body) {
        $jsonBody = ($Body | ConvertTo-Json -Compress -Depth 5)
        $headers["Content-Type"] = "application/json"
    }

    $uri = "$BaseUrl$Path"
    try {
        $resp = Invoke-WebRequest -UseBasicParsing -Method $Method -Uri $uri -Headers $headers -Body $jsonBody
        $parsed = $null
        if ($resp.Content) {
            $parsed = $resp.Content | ConvertFrom-Json
        }
        return [pscustomobject]@{
            Status = [int]$resp.StatusCode
            Body   = $parsed
        }
    } catch {
        $status = 0
        if ($_.Exception.Response) {
            $status = [int]$_.Exception.Response.StatusCode.value__
        }
        return [pscustomobject]@{
            Status = $status
            Body   = $null
        }
    }
}

function New-DemoPassword {
    $chars = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789"
    $buf = New-Object byte[] 16
    [System.Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($buf)
    -join ($buf | ForEach-Object { $chars[$_ % $chars.Length] })
}

$results = @()
$runSuffix = [guid]::NewGuid().ToString("N").Substring(0, 8)
$senderEmail = "demo-sender-$runSuffix@example.com"
$receiverEmail = "demo-receiver-$runSuffix@example.com"
$customerPassword = New-DemoPassword

# 1. Admin login
$adminLogin = Invoke-Api -Method "POST" -Path "/api/v1/auth/login" -Body @{
    email    = $env:ADMIN_EMAIL
    password = $env:ADMIN_PASSWORD
}
$results += [pscustomobject]@{ Step = "Admin login"; Status = $adminLogin.Status }
if ($adminLogin.Status -ne 200) {
    $results | Format-Table -AutoSize
    Write-Error "Admin login failed with HTTP $($adminLogin.Status)."
    exit 1
}
$adminToken = $adminLogin.Body.accessToken

# 2. Register 2 customer users
$reg1 = Invoke-Api -Method "POST" -Path "/api/v1/auth/register" -Body @{
    email    = $senderEmail
    password = $customerPassword
}
$results += [pscustomobject]@{ Step = "Register sender ($senderEmail)"; Status = $reg1.Status }

$reg2 = Invoke-Api -Method "POST" -Path "/api/v1/auth/register" -Body @{
    email    = $receiverEmail
    password = $customerPassword
}
$results += [pscustomobject]@{ Step = "Register receiver ($receiverEmail)"; Status = $reg2.Status }

if ($reg1.Status -ne 201 -or $reg2.Status -ne 201) {
    $results | Format-Table -AutoSize
    Write-Error "Customer registration failed."
    exit 1
}

# 3. Login both customers
$login1 = Invoke-Api -Method "POST" -Path "/api/v1/auth/login" -Body @{
    email    = $senderEmail
    password = $customerPassword
}
$results += [pscustomobject]@{ Step = "Login sender"; Status = $login1.Status }

$login2 = Invoke-Api -Method "POST" -Path "/api/v1/auth/login" -Body @{
    email    = $receiverEmail
    password = $customerPassword
}
$results += [pscustomobject]@{ Step = "Login receiver"; Status = $login2.Status }

if ($login1.Status -ne 200 -or $login2.Status -ne 200) {
    $results | Format-Table -AutoSize
    Write-Error "Customer login failed."
    exit 1
}
$senderToken = $login1.Body.accessToken
$receiverToken = $login2.Body.accessToken

# 4. Create USD accounts for sender and receiver
$acc1 = Invoke-Api -Method "POST" -Path "/api/v1/accounts" -Token $senderToken -Body @{
    currency            = "USD"
    initialDepositMinor = 0
}
$results += [pscustomobject]@{ Step = "Create sender account"; Status = $acc1.Status }

$acc2 = Invoke-Api -Method "POST" -Path "/api/v1/accounts" -Token $receiverToken -Body @{
    currency            = "USD"
    initialDepositMinor = 0
}
$results += [pscustomobject]@{ Step = "Create receiver account"; Status = $acc2.Status }

if ($acc1.Status -ne 201 -or $acc2.Status -ne 201) {
    $results | Format-Table -AutoSize
    Write-Error "Account creation failed."
    exit 1
}
$senderAccountId = $acc1.Body.id
$receiverAccountId = $acc2.Body.id

# 5. Admin funds sender account with 5,000,000 minor units ($50,000.00)
$deposit = Invoke-Api -Method "POST" -Path "/api/v1/accounts/$senderAccountId/deposits" `
    -Token $adminToken `
    -IdempotencyKey ([guid]::NewGuid().ToString()) `
    -Body @{ amountMinor = 5000000 }
$results += [pscustomobject]@{ Step = "Fund sender (5,000,000 USD minor)"; Status = $deposit.Status }

# 6a. 1 normal transfer (1,500 minor units = $15.00)
$normalTx = Invoke-Api -Method "POST" -Path "/api/v1/transfers" `
    -Token $senderToken `
    -IdempotencyKey ([guid]::NewGuid().ToString()) `
    -Body @{
        fromAccountId = $senderAccountId
        toAccountId   = $receiverAccountId
        amountMinor   = 1500
        currency      = "USD"
    }
$results += [pscustomobject]@{ Step = "Normal transfer (1,500)"; Status = $normalTx.Status }

# 6b. Burst of 6 transfers from sender within a few seconds (triggers SentinelPay VELOCITY: >4 per 60s)
for ($i = 1; $i -le 6; $i++) {
    $burstTx = Invoke-Api -Method "POST" -Path "/api/v1/transfers" `
        -Token $senderToken `
        -IdempotencyKey ([guid]::NewGuid().ToString()) `
        -Body @{
            fromAccountId = $senderAccountId
            toAccountId   = $receiverAccountId
            amountMinor   = 2500
            currency      = "USD"
        }
    $results += [pscustomobject]@{ Step = "Burst transfer $i/6 (2,500)"; Status = $burstTx.Status }
}

# 6c. 1 high-value transfer > 1,000,000 minor units (triggers SentinelPay HIGH_VALUE)
$highValueTx = Invoke-Api -Method "POST" -Path "/api/v1/transfers" `
    -Token $senderToken `
    -IdempotencyKey ([guid]::NewGuid().ToString()) `
    -Body @{
        fromAccountId = $senderAccountId
        toAccountId   = $receiverAccountId
        amountMinor   = 1500000
        currency      = "USD"
    }
$results += [pscustomobject]@{ Step = "High-value transfer (1,500,000)"; Status = $highValueTx.Status }

Write-Host ""
Write-Host "=== LedgerCore Demo Burst Summary ==="
Write-Host "Sender Account:   $senderAccountId"
Write-Host "Receiver Account: $receiverAccountId"
$results | Format-Table -AutoSize
