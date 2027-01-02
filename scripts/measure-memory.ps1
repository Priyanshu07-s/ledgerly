param(
    [int]$Port = 18080,
    [int]$LoadTransfers = 30
)

$ErrorActionPreference = 'Stop'

$repoRoot = Split-Path -Parent $PSScriptRoot
$serverDir = Join-Path $repoRoot 'server'

function Get-JavaExecutable {
    if (-not [string]::IsNullOrWhiteSpace($env:JAVA_HOME)) {
        $candidate = Join-Path $env:JAVA_HOME 'bin\java.exe'
        if (Test-Path $candidate) {
            return (Resolve-Path $candidate).Path
        }
    }

    $jdkCandidates = Get-ChildItem -Path 'C:\Program Files\Java' -Directory -Filter 'jdk-*' -ErrorAction SilentlyContinue |
        Sort-Object Name -Descending
    foreach ($jdk in $jdkCandidates) {
        $candidate = Join-Path $jdk.FullName 'bin\java.exe'
        if (Test-Path $candidate) {
            return (Resolve-Path $candidate).Path
        }
    }

    $cmd = Get-Command java.exe -ErrorAction SilentlyContinue
    if ($cmd) {
        return $cmd.Source
    }
    throw 'Could not locate java.exe. Set JAVA_HOME or install JDK 25.'
}

function Get-JavaVersionString([string]$javaExecutable) {
    $psi = New-Object System.Diagnostics.ProcessStartInfo
    $psi.FileName = $javaExecutable
    $psi.Arguments = '-version'
    $psi.RedirectStandardOutput = $true
    $psi.RedirectStandardError = $true
    $psi.UseShellExecute = $false
    $psi.CreateNoWindow = $true

    $p = New-Object System.Diagnostics.Process
    $p.StartInfo = $psi
    [void]$p.Start()
    $stdout = $p.StandardOutput.ReadToEnd()
    $stderr = $p.StandardError.ReadToEnd()
    $p.WaitForExit()

    $combined = @($stderr, $stdout) -join "`n"
    $firstLine = ($combined -split "`r?`n" | Where-Object { -not [string]::IsNullOrWhiteSpace($_) } | Select-Object -First 1)
    if ([string]::IsNullOrWhiteSpace($firstLine)) {
        throw "Unable to read java -version output from $javaExecutable"
    }
    return $firstLine.Trim()
}

function Get-ListenerPidsOnPort([int]$targetPort) {
    $pids = @()
    if (Get-Command Get-NetTCPConnection -ErrorAction SilentlyContinue) {
        $conns = Get-NetTCPConnection -LocalPort $targetPort -State Listen -ErrorAction SilentlyContinue
        if ($conns) {
            $pids = @($conns | Select-Object -ExpandProperty OwningProcess -Unique | Where-Object { $_ -gt 0 })
            return $pids
        }
    }

    $lines = & netstat.exe -ano -p TCP 2>$null
    $pattern = "^\s*TCP\s+\S+:$targetPort\s+\S+\s+LISTENING\s+(\d+)\s*$"
    foreach ($line in $lines) {
        if ($line -match $pattern) {
            $pidVal = [int]$Matches[1]
            if ($pidVal -gt 0 -and ($pids -notcontains $pidVal)) {
                $pids += $pidVal
            }
        }
    }
    return $pids
}

function Test-IsDescendantOrSelf([int]$candidatePid, [int]$ancestorPid) {
    if ($candidatePid -eq $ancestorPid) {
        return $true
    }
    $visited = New-Object 'System.Collections.Generic.HashSet[int]'
    $current = $candidatePid
    while ($current -gt 0 -and $visited.Add($current)) {
        $procInfo = Get-CimInstance Win32_Process -Filter "ProcessId = $current" -ErrorAction SilentlyContinue
        if (-not $procInfo) {
            break
        }
        $parent = [int]$procInfo.ParentProcessId
        if ($parent -eq $ancestorPid) {
            return $true
        }
        $current = $parent
    }
    return $false
}

function Stop-ProcessTree([int]$rootPid) {
    if ($rootPid -le 0) {
        return
    }
    $children = Get-CimInstance Win32_Process -Filter "ParentProcessId = $rootPid" -ErrorAction SilentlyContinue
    foreach ($child in $children) {
        Stop-ProcessTree -rootPid ([int]$child.ProcessId)
    }
    $target = Get-Process -Id $rootPid -ErrorAction SilentlyContinue
    if ($target -and -not $target.HasExited) {
        Stop-Process -Id $rootPid -Force -ErrorAction SilentlyContinue
        try {
            $target.WaitForExit(5000) | Out-Null
        } catch { }
    }
}

function Format-MiB([long]$bytes) {
    return [math]::Round($bytes / 1MB, 2)
}

function Convert-SizeToMiB([double]$value, [string]$unit) {
    switch ($unit.ToUpperInvariant()) {
        'B' { return [math]::Round($value / 1MB, 2) }
        'K' { return [math]::Round(($value * 1KB) / 1MB, 2) }
        'M' { return [math]::Round($value, 2) }
        'G' { return [math]::Round(($value * 1GB) / 1MB, 2) }
        default { return $null }
    }
}

function Get-HeapFromJcmd([int]$processId, [string]$jcmdExe) {
    if ([string]::IsNullOrWhiteSpace($jcmdExe) -or -not (Test-Path $jcmdExe)) {
        return $null
    }
    $psi = New-Object System.Diagnostics.ProcessStartInfo
    $psi.FileName = $jcmdExe
    $psi.Arguments = "$processId GC.heap_info"
    $psi.RedirectStandardOutput = $true
    $psi.RedirectStandardError = $true
    $psi.UseShellExecute = $false
    $psi.CreateNoWindow = $true

    $p = New-Object System.Diagnostics.Process
    $p.StartInfo = $psi
    [void]$p.Start()
    if (-not $p.WaitForExit(10000)) {
        try { $p.Kill() } catch { }
        return $null
    }
    $out = $p.StandardOutput.ReadToEnd()
    if ($p.ExitCode -ne 0 -or [string]::IsNullOrWhiteSpace($out)) {
        return $null
    }
    if ($out -match 'total\s+([\d.]+)([BKMG]),\s+used\s+([\d.]+)([BKMG])') {
        $committedMiB = Convert-SizeToMiB ([double]$Matches[1]) $Matches[2]
        $usedMiB = Convert-SizeToMiB ([double]$Matches[3]) $Matches[4]
        if ($null -ne $committedMiB -and $null -ne $usedMiB) {
            return [pscustomobject]@{
                HeapCommittedMiB = $committedMiB
                HeapUsedMiB      = $usedMiB
            }
        }
    }
    return $null
}

function Get-HeapFromActuator([string]$baseUrl, [hashtable]$headers) {
    try {
        $usedResp = Invoke-RestMethod -Uri "$baseUrl/actuator/metrics/jvm.memory.used?tag=area:heap" -Method Get -Headers $headers -TimeoutSec 5
        $commResp = Invoke-RestMethod -Uri "$baseUrl/actuator/metrics/jvm.memory.committed?tag=area:heap" -Method Get -Headers $headers -TimeoutSec 5
        $usedBytes = [double]$usedResp.measurements[0].value
        $commBytes = [double]$commResp.measurements[0].value
        return [pscustomobject]@{
            HeapUsedMiB      = [math]::Round($usedBytes / 1MB, 2)
            HeapCommittedMiB = [math]::Round($commBytes / 1MB, 2)
        }
    } catch {
        return $null
    }
}

function Get-ProcessMemorySample([int]$processId, [string]$jcmdExe, [string]$baseUrl, [hashtable]$adminHeaders) {
    $p = Get-Process -Id $processId -ErrorAction Stop
    $p.Refresh()

    $workingSetMiB = Format-MiB $p.WorkingSet64
    $privateMemMiB = Format-MiB $p.PrivateMemorySize64
    $peakWorkingSetMiB = Format-MiB $p.PeakWorkingSet64

    if ($workingSetMiB -lt 50) {
        throw "Refusing invalid memory measurement for PID ${processId}: WorkingSet=${workingSetMiB} MiB is under 50 MiB."
    }

    $heap = Get-HeapFromJcmd -processId $processId -jcmdExe $jcmdExe
    if ($null -eq $heap -and $adminHeaders) {
        $heap = Get-HeapFromActuator -baseUrl $baseUrl -headers $adminHeaders
    }
    if ($null -eq $heap -or $null -eq $heap.HeapUsedMiB -or $null -eq $heap.HeapCommittedMiB) {
        throw "Refusing incomplete memory measurement for PID ${processId}: JVM heap values are missing."
    }

    return [pscustomobject]@{
        WorkingSetMiB      = $workingSetMiB
        PrivateMemoryMiB   = $privateMemMiB
        PeakWorkingSetMiB  = $peakWorkingSetMiB
        HeapCommittedMiB   = $heap.HeapCommittedMiB
        HeapUsedMiB        = $heap.HeapUsedMiB
    }
}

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

$existingListeners = Get-ListenerPidsOnPort -targetPort $Port
if ($existingListeners.Count -gt 0) {
    throw ("Refusing to start: port $Port is already in use by PID(s): " + ($existingListeners -join ', '))
}

$javaExe = Get-JavaExecutable
$javaVer = Get-JavaVersionString -javaExecutable $javaExe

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

Write-Host "[2/4] Starting $($jarFile.Name) with -Xmx300m using $javaExe against ledgerly_dev on port $Port..."

$javaArgs = @(
    '-Xmx300m',
    '-jar', $jarFile.FullName,
    "--server.port=$Port",
    '--management.endpoints.web.exposure.include=health,metrics',
    '--ledgerly.security.rate-limit.login-per-minute=100',
    '--ledgerly.security.rate-limit.transfer-per-minute=1000'
)

$proc = Start-Process -FilePath $javaExe `
    -ArgumentList $javaArgs `
    -WorkingDirectory $serverDir `
    -RedirectStandardOutput $stdoutLog `
    -RedirectStandardError $stderrLog `
    -PassThru

$listenerPid = 0

try {
    $adminJwt = $null
    $deadline = (Get-Date).AddSeconds(60)
    $loginPayload = @{
        username = 'admin'
        password = $env:LEDGERLY_SEED_ADMIN_PASSWORD
    } | ConvertTo-Json -Compress

    while ((Get-Date) -lt $deadline) {
        if ($proc.HasExited) {
            throw "Launched process (PID $($proc.Id)) exited unexpectedly with code $($proc.ExitCode). Inspect $stderrLog"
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

    $portPids = Get-ListenerPidsOnPort -targetPort $Port
    if ($portPids.Count -ne 1) {
        throw ("Expected exactly 1 process listening on port $Port, found: " + ($portPids -join ', '))
    }
    $listenerPid = [int]$portPids[0]

    $listenerCim = Get-CimInstance Win32_Process -Filter "ProcessId = $listenerPid" -ErrorAction Stop
    if (-not (Test-IsDescendantOrSelf -candidatePid $listenerPid -ancestorPid $proc.Id)) {
        throw "Port $Port listener PID $listenerPid is not the launched process PID $($proc.Id) or a child of it."
    }
    $cmdLine = [string]$listenerCim.CommandLine
    if ($cmdLine -notmatch '-Xmx300m\b' -or $cmdLine -notlike "*$($jarFile.Name)*") {
        throw "Listening process PID $listenerPid is not running $($jarFile.Name) with -Xmx300m."
    }

    $jcmdCandidate = Join-Path (Split-Path -Parent $listenerCim.ExecutablePath) 'jcmd.exe'
    $adminHeaders = @{ Authorization = "Bearer $adminJwt" }

    $startupMem = Get-ProcessMemorySample -processId $listenerPid -jcmdExe $jcmdCandidate -baseUrl $baseUrl -adminHeaders $adminHeaders
    Write-Host "[3/4] Startup total process memory (listener PID $listenerPid):"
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

    $postLoadMem = Get-ProcessMemorySample -processId $listenerPid -jcmdExe $jcmdCandidate -baseUrl $baseUrl -adminHeaders $adminHeaders
    $adminJwt = $null
    $clientJwt = $null
    $adminHeaders = $null
    $clientHeaders = $null

    $commitHash = 'unknown'
    try {
        $commitHash = (git -C $repoRoot rev-parse --short HEAD 2>$null).Trim()
    } catch { }

    $osCaption = (Get-CimInstance Win32_OperatingSystem).Caption
    $cpuCount = [Environment]::ProcessorCount

    Write-Host ''
    Write-Host '=== Ledgerly -Xmx300m Process Memory Report (ledgerly_dev) ==='
    Write-Host ("Date:              {0}" -f (Get-Date -Format 'yyyy-MM-dd HH:mm:ss zzz'))
    Write-Host ("Commit:            {0}" -f $commitHash)
    Write-Host ("Machine:           {0}, {1} logical CPUs" -f $osCaption, $cpuCount)
    Write-Host ("Runtime:           {0} (-Xmx300m)" -f $javaVer)
    Write-Host ("Jar:               {0} (PID {1})" -f $jarFile.Name, $listenerPid)
    Write-Host ("Load:              {0} transfers + account/tx queries + reconciliation (clean={1})" -f $LoadTransfers, $recon.clean)
    Write-Host ("After Startup:     WorkingSet={0} MiB | PrivateMemory={1} MiB | PeakWorkingSet={2} MiB | HeapUsed={3} MiB | HeapCommitted={4} MiB" -f `
        $startupMem.WorkingSetMiB, $startupMem.PrivateMemoryMiB, $startupMem.PeakWorkingSetMiB, `
        $startupMem.HeapUsedMiB, $startupMem.HeapCommittedMiB)
    Write-Host ("After Short Load:  WorkingSet={0} MiB | PrivateMemory={1} MiB | PeakWorkingSet={2} MiB | HeapUsed={3} MiB | HeapCommitted={4} MiB" -f `
        $postLoadMem.WorkingSetMiB, $postLoadMem.PrivateMemoryMiB, $postLoadMem.PeakWorkingSetMiB, `
        $postLoadMem.HeapUsedMiB, $postLoadMem.HeapCommittedMiB)
} finally {
    if ($listenerPid -gt 0) {
        Stop-ProcessTree -rootPid $listenerPid
    }
    if ($proc) {
        Stop-ProcessTree -rootPid $proc.Id
    }
}
