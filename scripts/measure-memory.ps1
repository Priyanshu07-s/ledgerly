param(
    [int]$Port = 18080,
    [int]$LoadTransfers = 30
)

$ErrorActionPreference = 'Stop'

$repoRoot = Split-Path -Parent $PSScriptRoot
$serverDir = Join-Path $repoRoot 'server'

$requiredEnvVars = @(
    'LEDGERLY_DB_URL',
    'LEDGERLY_APP_DB_USER',
    'LEDGERLY_APP_DB_PASSWORD',
    'LEDGERLY_DB_USER',
    'LEDGERLY_DB_PASSWORD',
    'LEDGERLY_JWT_SECRET',
    'LEDGERLY_SEED_ADMIN_PASSWORD',
    'LEDGERLY_SEED_ANALYST_PASSWORD',
    'LEDGERLY_SEED_CLIENT_PASSWORD'
)

$missing = @()
foreach ($name in $requiredEnvVars) {
    $val = [Environment]::GetEnvironmentVariable($name)
    if ([string]::IsNullOrWhiteSpace($val)) {
        $missing += $name
    }
}
if ($missing.Count -gt 0) {
    throw ("Missing required environment variables (names only): " + ($missing -join ', '))
}

$dbUrl = $env:LEDGERLY_DB_URL
if ($dbUrl -match '(?i)_test(\?|$|/)') {
    throw 'Refusing to run against a *_test database. Set LEDGERLY_DB_URL to ledgerly_dev.'
}
if ($dbUrl -notmatch '(?i)ledgerly_dev(\?|$|/)') {
    throw 'LEDGERLY_DB_URL must point to ledgerly_dev.'
}

function Format-MiB([long]$bytes) {
    return [math]::Round($bytes / 1MB, 2)
}

function Get-ProcessMemorySample([int]$processId, [bool]$hasJcmd) {
    $p = Get-Process -Id $processId
    $p.Refresh()
    $heapUsedMiB = $null
    $heapCommittedMiB = $null

    if ($hasJcmd) {
        try {
            $jcmdOut = & jcmd $processId GC.heap_info 2>$null
            $joined = ($jcmdOut | Out-String)
            if ($joined -match 'total\s+(\d+)K,\s+used\s+(\d+)K') {
                $heapCommittedMiB = [math]::Round(([long]$Matches[1] * 1KB) / 1MB, 2)
                $heapUsedMiB = [math]::Round(([long]$Matches[2] * 1KB) / 1MB, 2)
            }
        } catch {
            # Ignore if jcmd is unavailable or restricted
        }
    }

    return [pscustomobject]@{
        WorkingSetMiB      = Format-MiB $p.WorkingSet64
        PrivateMemoryMiB   = Format-MiB $p.PrivateMemorySize64
        PeakWorkingSetMiB  = Format-MiB $p.PeakWorkingSet64
        HeapCommittedMiB   = $heapCommittedMiB
        HeapUsedMiB        = $heapUsedMiB
    }
}

Write-Host '[1/4] Building executable jar (.\mvnw.cmd -DskipTests package)...'
Push-Location $serverDir
try {
    & .\mvnw.cmd -DskipTests package
    if ($LASTEXITCODE -ne 0) {
        throw "Maven package failed with exit code $LASTEXITCODE"
    }
} finally {
    Pop-Location
}

$targetDir = Join-Path $serverDir 'target'
$jarFile = Get-ChildItem -Path $targetDir -Filter 'ledgerly-server-*.jar' |
    Where-Object { $_.Name -notlike '*.original' -and $_.Name -notlike '*-sources*' -and $_.Name -notlike '*-javadoc*' } |
    Sort-Object LastWriteTime -Descending |
    Select-Object -First 1

if (-not $jarFile) {
    throw "Could not find packaged jar under $targetDir"
}

$logDir = Join-Path $targetDir 'memory-run'
New-Item -ItemType Directory -Path $logDir -Force | Out-Null
$stdoutLog = Join-Path $logDir 'app-stdout.log'
$stderrLog = Join-Path $logDir 'app-stderr.log'

$baseUrl = "http://127.0.0.1:$Port"
$hasJcmd = [bool](Get-Command jcmd -ErrorAction SilentlyContinue)

Write-Host "[2/4] Starting $($jarFile.Name) with -Xmx300m against ledgerly_dev on port $Port..."

$javaArgs = @(
    '-Xmx300m',
    '-jar', $jarFile.FullName,
    "--server.port=$Port",
    '--ledgerly.security.rate-limit.login-per-minute=100',
    '--ledgerly.security.rate-limit.transfer-per-minute=1000'
)

$proc = Start-Process -FilePath 'java' `
    -ArgumentList $javaArgs `
    -WorkingDirectory $serverDir `
    -RedirectStandardOutput $stdoutLog `
    -RedirectStandardError $stderrLog `
    -PassThru

try {
    $adminJwt = $null
    $deadline = (Get-Date).AddSeconds(60)
    $loginPayload = @{
        username = 'admin'
        password = $env:LEDGERLY_SEED_ADMIN_PASSWORD
    } | ConvertTo-Json -Compress

    while ((Get-Date) -lt $deadline) {
        if ($proc.HasExited) {
            throw "Application exited unexpectedly with code $($proc.ExitCode). Inspect $stderrLog"
        }
        try {
            $loginResp = Invoke-RestMethod -Uri "$baseUrl/api/auth/login" `
                -Method Post `
                -ContentType 'application/json' `
                -Body $loginPayload `
                -TimeoutSec 3
            $adminJwt = $loginResp.accessToken
            break
        } catch {
            Start-Sleep -Milliseconds 500
        }
    }
    $loginPayload = $null

    if ([string]::IsNullOrEmpty($adminJwt)) {
        throw "Timed out waiting for application startup/login on $baseUrl. Inspect $stdoutLog"
    }

    $startupMem = Get-ProcessMemorySample -processId $proc.Id -hasJcmd $hasJcmd
    Write-Host "[3/4] Startup total process memory (PID $($proc.Id)):"
    Write-Host ("      WorkingSet={0} MiB, PrivateMemory={1} MiB, PeakWorkingSet={2} MiB, HeapUsed={3} MiB, HeapCommitted={4} MiB" -f `
        $startupMem.WorkingSetMiB, $startupMem.PrivateMemoryMiB, $startupMem.PeakWorkingSetMiB, `
        $startupMem.HeapUsedMiB, $startupMem.HeapCommittedMiB)

    $clientLoginPayload = @{
        username = 'client'
        password = $env:LEDGERLY_SEED_CLIENT_PASSWORD
    } | ConvertTo-Json -Compress
    $clientLoginResp = Invoke-RestMethod -Uri "$baseUrl/api/auth/login" `
        -Method Post `
        -ContentType 'application/json' `
        -Body $clientLoginPayload `
        -TimeoutSec 10
    $clientLoginPayload = $null
    $clientJwt = $clientLoginResp.accessToken

    $adminHeaders = @{ Authorization = "Bearer $adminJwt" }
    $clientHeaders = @{ Authorization = "Bearer $clientJwt" }

    $srcAcc = Invoke-RestMethod -Uri "$baseUrl/api/accounts" -Method Post -Headers $adminHeaders `
        -ContentType 'application/json' `
        -Body (@{ accountType = 'CUSTOMER_WALLET'; currency = 'USD'; ownerClientId = 'client-1' } | ConvertTo-Json -Compress) `
        -TimeoutSec 10
    $dstAcc = Invoke-RestMethod -Uri "$baseUrl/api/accounts" -Method Post -Headers $adminHeaders `
        -ContentType 'application/json' `
        -Body (@{ accountType = 'CUSTOMER_WALLET'; currency = 'USD'; ownerClientId = 'client-1' } | ConvertTo-Json -Compress) `
        -TimeoutSec 10

    $fundHeaders = @{
        Authorization = "Bearer $adminJwt"
        'Idempotency-Key' = "mem-fund-$([guid]::NewGuid())"
    }
    Invoke-RestMethod -Uri "$baseUrl/api/transfers" -Method Post -Headers $fundHeaders `
        -ContentType 'application/json' `
        -Body (@{ sourceAccountId = 1; destinationAccountId = $srcAcc.id; amountMinor = 100000; memo = 'memory-load-seed' } | ConvertTo-Json -Compress) `
        -TimeoutSec 10 | Out-Null

    Write-Host "[4/4] Running short HTTP load ($LoadTransfers transfers + reads + reconciliation) against ledgerly_dev..."
    for ($i = 1; $i -le $LoadTransfers; $i++) {
        $txHeaders = @{
            Authorization = "Bearer $clientJwt"
            'Idempotency-Key' = "mem-tx-$i-$([guid]::NewGuid())"
        }
        Invoke-RestMethod -Uri "$baseUrl/api/transfers" -Method Post -Headers $txHeaders `
            -ContentType 'application/json' `
            -Body (@{ sourceAccountId = $srcAcc.id; destinationAccountId = $dstAcc.id; amountMinor = 100; memo = "mem-load-$i" } | ConvertTo-Json -Compress) `
            -TimeoutSec 10 | Out-Null
    }

    Invoke-RestMethod -Uri "$baseUrl/api/accounts?page=0&size=20" -Method Get -Headers $clientHeaders -TimeoutSec 10 | Out-Null
    Invoke-RestMethod -Uri "$baseUrl/api/transactions?page=0&size=20" -Method Get -Headers $clientHeaders -TimeoutSec 10 | Out-Null
    $recon = Invoke-RestMethod -Uri "$baseUrl/api/reconciliation" -Method Post -Headers $adminHeaders -TimeoutSec 15
    if (-not $recon.clean) {
        throw 'Reconciliation reported discrepancies after load.'
    }

    $postLoadMem = Get-ProcessMemorySample -processId $proc.Id -hasJcmd $hasJcmd
    $adminJwt = $null
    $clientJwt = $null

    $commitHash = 'unknown'
    try {
        $commitHash = (git -C $repoRoot rev-parse --short HEAD 2>$null).Trim()
    } catch { }

    $osCaption = (Get-CimInstance Win32_OperatingSystem).Caption
    $cpuCount = [Environment]::ProcessorCount
    $javaVer = (& java -version 2>&1 | Select-Object -First 1)

    Write-Host ''
    Write-Host '=== Ledgerly -Xmx300m Process Memory Report (ledgerly_dev) ==='
    Write-Host ("Date:              {0}" -f (Get-Date -Format 'yyyy-MM-dd HH:mm:ss zzz'))
    Write-Host ("Commit:            {0}" -f $commitHash)
    Write-Host ("Machine:           {0}, {1} logical CPUs" -f $osCaption, $cpuCount)
    Write-Host ("Runtime:           {0} (-Xmx300m)" -f $javaVer)
    Write-Host ("Jar:               {0}" -f $jarFile.Name)
    Write-Host ("Load:              {0} transfers + account/tx queries + reconciliation (clean={1})" -f $LoadTransfers, $recon.clean)
    Write-Host ("After Startup:     WorkingSet={0} MiB | PrivateMemory={1} MiB | PeakWorkingSet={2} MiB | HeapUsed={3} MiB | HeapCommitted={4} MiB" -f `
        $startupMem.WorkingSetMiB, $startupMem.PrivateMemoryMiB, $startupMem.PeakWorkingSetMiB, `
        $startupMem.HeapUsedMiB, $startupMem.HeapCommittedMiB)
    Write-Host ("After Short Load:  WorkingSet={0} MiB | PrivateMemory={1} MiB | PeakWorkingSet={2} MiB | HeapUsed={3} MiB | HeapCommitted={4} MiB" -f `
        $postLoadMem.WorkingSetMiB, $postLoadMem.PrivateMemoryMiB, $postLoadMem.PeakWorkingSetMiB, `
        $postLoadMem.HeapUsedMiB, $postLoadMem.HeapCommittedMiB)
} finally {
    if ($proc -and -not $proc.HasExited) {
        Stop-Process -Id $proc.Id -Force
        $proc.WaitForExit(10000) | Out-Null
    }
}
