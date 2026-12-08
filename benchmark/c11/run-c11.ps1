param(
    [Parameter(Mandatory = $true)]
    [ValidatePattern('^[a-z0-9-]+$')]
    [string]$RunName,
    [ValidateSet('smoke', 'load', 'hot-wallet')]
    [string]$Profile = 'load',
    [switch]$Official,
    [ValidatePattern('^phase2-c11b(?:-[a-z0-9-]+)?$')]
    [string]$ComposeProject = 'phase2-c11b',
    [string]$K6Image = 'grafana/k6@sha256:3d8e5c7f1d53ec59408c2ffbd9943602a0985ffcbd4a2430ec00f3ffca89796e'
)

$ErrorActionPreference = 'Stop'
$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
$composeFile = Join-Path $PSScriptRoot 'compose.yml'
$runDir = Join-Path $repoRoot "benchmark\evidence\C11-B\$RunName"
$envFile = Join-Path ([System.IO.Path]::GetTempPath()) "phase2-c11-$([guid]::NewGuid().ToString('N')).env"
$tokenFile = Join-Path ([System.IO.Path]::GetTempPath()) "phase2-c11-token-$([guid]::NewGuid().ToString('N')).txt"
$sampler = $null
$started = $false
$script:runFailures = [System.Collections.Generic.List[string]]::new()
$script:evidenceErrors = [System.Collections.Generic.List[string]]::new()

if ($Official -and $Profile -eq 'smoke') {
    throw 'An official C11 run must use load or hot-wallet; smoke is validation only.'
}
if (Test-Path -LiteralPath $runDir) {
    throw "Run directory already exists; refusing to overwrite evidence: $runDir"
}
$statusAtStart = @(git -C $repoRoot status --porcelain)
$sourceChangesAtStart = @($statusAtStart | Where-Object {
    $_.Substring(3).Replace('\', '/') -notlike 'benchmark/evidence/C11-B/*'
})
if ($Official -and $sourceChangesAtStart.Count -gt 0) {
    throw 'Official evidence requires committed source; only earlier C11 evidence may be uncommitted.'
}

function Invoke-Docker([string[]]$Arguments) {
    & docker @Arguments
    if ($LASTEXITCODE -ne 0) {
        throw "docker failed ($LASTEXITCODE)"
    }
}

function Invoke-Compose([string[]]$Arguments) {
    & docker compose --env-file $envFile -p $ComposeProject -f $composeFile @Arguments
    if ($LASTEXITCODE -ne 0) {
        throw "docker compose failed ($LASTEXITCODE)"
    }
}

function Invoke-ReconciliationCommand([string]$Command, [string]$BaselineId, [string]$OutputFile) {
    $args = @(
        'compose', '--env-file', $envFile, '-p', $ComposeProject, '-f', $composeFile,
        'run', '--rm', '--no-deps',
        '-e', 'APP_OUTBOX_WORKER_ENABLED=false',
        'app1',
        '--spring.main.web-application-type=none',
        "--app.reconciliation.command=$Command",
        "--app.reconciliation.baseline-id=$BaselineId",
        '--app.reconciliation.batch-size=500',
        '--app.reconciliation.max-findings=10000'
    )
    if ($Command -eq 'baseline') { $args += '--app.reconciliation.writers-drained=true' }
    & docker @args 2>&1 | Set-Content -LiteralPath $OutputFile -Encoding utf8
    if ($LASTEXITCODE -ne 0) { throw "Reconciliation $Command command failed" }
}

function Invoke-EvidenceStep([string]$Name, [scriptblock]$Action) {
    try {
        & $Action
        return $true
    }
    catch {
        $script:evidenceErrors.Add("${Name}: $($_.Exception.Message)")
        return $false
    }
}

function Stop-SamplerSafely {
    if ($script:sampler -and -not $script:sampler.HasExited) {
        Stop-Process -Id $script:sampler.Id
        $script:sampler.WaitForExit()
    }
}

function New-MonitoringIdentity([string]$Name, [string]$Password) {
    $body = @{
        username = $Name
        password = $Password
        fullName = 'C11 Metrics Observer'
        email = "$Name@test.local"
    } | ConvertTo-Json -Compress
    Invoke-RestMethod -Method Post -Uri 'http://127.0.0.1:18080/api/v1/auth/register' `
        -ContentType 'application/json' -Body $body | Out-Null
    $login = @{ username = $Name; password = $Password } | ConvertTo-Json -Compress
    $response = Invoke-RestMethod -Method Post -Uri 'http://127.0.0.1:18080/api/v1/auth/login' `
        -ContentType 'application/json' -Body $login
    $token = $response.data.accessToken
    if (-not $token) { throw 'Monitoring login did not return an access token' }
    [System.IO.File]::WriteAllText($tokenFile, $token, [System.Text.UTF8Encoding]::new($false))
}

function Wait-OutboxDrain([int]$TimeoutSeconds = 120) {
    $deadline = [DateTime]::UtcNow.AddSeconds($TimeoutSeconds)
    do {
        $remaining = (& docker exec c11-mysql sh -c `
            'mysql -uc11app -p"$MYSQL_PASSWORD" -N -B digitalwallet_db -e "SELECT COUNT(*) FROM outbox_events WHERE status IN (''PENDING'',''CLAIMED'')"').Trim()
        if ($LASTEXITCODE -ne 0) { throw 'Cannot inspect outbox drain state' }
        if ($remaining -eq '0') { return }
        Start-Sleep -Seconds 1
    } while ([DateTime]::UtcNow -lt $deadline)
    throw "Outbox did not drain within $TimeoutSeconds seconds (remaining=$remaining)"
}

Push-Location $repoRoot
try {
    $baseSha = (git rev-parse HEAD).Trim()
    $sourceFingerprint = (& python (Join-Path $repoRoot 'benchmark\scripts\source_provenance.py') `
        fingerprint --repo-root $repoRoot).Trim()
    if ($LASTEXITCODE -ne 0 -or -not $sourceFingerprint) {
        throw 'Cannot compute the SUT source fingerprint'
    }

    $rootPassword = ([guid]::NewGuid().ToString('N') + [guid]::NewGuid().ToString('N'))
    $appPassword = ([guid]::NewGuid().ToString('N') + [guid]::NewGuid().ToString('N'))
    $jwtSecret = ([guid]::NewGuid().ToString('N') + [guid]::NewGuid().ToString('N'))
    $imageTag = $baseSha.Substring(0, 12)
    @(
        "C11_MYSQL_ROOT_PASSWORD=$rootPassword"
        "C11_MYSQL_APP_PASSWORD=$appPassword"
        "C11_JWT_SECRET=$jwtSecret"
        "C11_SOURCE_SHA=$baseSha"
        "C11_SOURCE_FINGERPRINT=$sourceFingerprint"
        "C11_IMAGE_TAG=$imageTag"
    ) | Set-Content -LiteralPath $envFile -Encoding utf8

    # This removes only the fixed, C11-owned Compose project/volume after the
    # exact project name and compose file above have been resolved.
    & docker compose --env-file $envFile -p $ComposeProject -f $composeFile down -v --remove-orphans 2>$null
    Invoke-Compose @('build', '--pull', 'app1')
    Invoke-Compose @('up', '-d', '--wait', 'mysql', 'app1')
    $started = $true

    $builtImageId = (& docker image inspect "phase2-c11-app:$imageTag" --format '{{.Id}}').Trim()
    $runningImageId = (& docker inspect c11-app-1 --format '{{.Image}}').Trim()
    $imageRevision = (& docker image inspect $builtImageId --format '{{index .Config.Labels "org.opencontainers.image.revision"}}').Trim()
    $imageFingerprint = (& docker image inspect $builtImageId --format '{{index .Config.Labels "io.mangobird.phase2.source-fingerprint"}}').Trim()
    & python (Join-Path $repoRoot 'benchmark\scripts\source_provenance.py') verify `
        --expected-revision $baseSha --expected-fingerprint $sourceFingerprint `
        --built-image-id $builtImageId --running-image-id $runningImageId `
        --image-revision $imageRevision --image-fingerprint $imageFingerprint
    if ($LASTEXITCODE -ne 0) { throw 'SUT image/source provenance verification failed' }

    New-Item -ItemType Directory -Path $runDir | Out-Null
    $baselineId = [guid]::NewGuid().ToString()
    Invoke-ReconciliationCommand 'baseline' $baselineId (Join-Path $runDir 'reconciliation-baseline.log')

    $monitorName = "c11_metrics_$($RunName.Replace('-', '_'))"
    $monitorPassword = "C11!$([guid]::NewGuid().ToString('N'))"
    New-MonitoringIdentity $monitorName $monitorPassword

    $metadata = [ordered]@{
        runName = $RunName
        official = [bool]$Official
        profile = $Profile
        baseSha = $baseSha
        applicationImageId = $runningImageId
        applicationSourceFingerprint = $sourceFingerprint
        applicationRevisionLabel = $imageRevision
        sutProvenanceVerified = $true
        sourceDirtyAtStart = $sourceChangesAtStart.Count -gt 0
        priorEvidencePresentAtStart = $statusAtStart.Count -gt $sourceChangesAtStart.Count
        reconciliationBaselineId = $baselineId
        startedAt = (Get-Date).ToUniversalTime().ToString('o')
        os = [System.Environment]::OSVersion.VersionString
        cpu = (Get-CimInstance Win32_Processor | Select-Object -First 1 -ExpandProperty Name).Trim()
        logicalProcessors = [System.Environment]::ProcessorCount
        totalMemoryBytes = [int64](Get-CimInstance Win32_ComputerSystem).TotalPhysicalMemory
        dockerServer = (& docker version --format '{{.Server.Version}}').Trim()
        dockerCpus = [int](& docker info --format '{{.NCPU}}')
        dockerMemoryBytes = [int64](& docker info --format '{{.MemTotal}}')
        mysqlImage = 'mysql:8.4@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902'
        k6Image = $K6Image
        composeProject = $ComposeProject
        worker = 'enabled; concurrency=8; batch=100; active=50ms; idle=1s; lease=30s; maxAttempts=5; jitter<=250ms'
        monitoring = 'Prometheus only at http://127.0.0.1:19091/actuator/prometheus with bearer token; legacy Actuator scraping disabled.'
        monitoringWallets = 1
        topology = 'SUT, MySQL and Dockerized k6 are separate containers on one Docker Desktop host; management is bound to host loopback only.'
        limitation = 'Shared-host contention and the current Docker Desktop memory limit are recorded; this is not an isolated capacity result.'
    }
    $metadata | ConvertTo-Json -Depth 5 | Set-Content (Join-Path $runDir 'metadata.json') -Encoding utf8

    $samplerArgs = @(
        (Join-Path $repoRoot 'digitalwallet-stress-test\monitor\sampler.py'),
        '--interval', '2', '--out', (Join-Path $runDir 'sampler.csv'),
        '--disable-actuator',
        '--prometheus-url', 'http://127.0.0.1:19091/actuator/prometheus',
        '--bearer-token-file', $tokenFile,
        '--docker-containers', 'c11-app-1', 'c11-mysql',
        '--mysql-container', 'c11-mysql'
    )
    $sampler = Start-Process python -ArgumentList $samplerArgs -WindowStyle Hidden -PassThru `
        -RedirectStandardOutput (Join-Path $runDir 'sampler.stdout.log') `
        -RedirectStandardError (Join-Path $runDir 'sampler.stderr.log')

    $containerRunDir = "/work/benchmark/evidence/C11-B/$RunName"
    $dockerArgs = @(
        'run', '--rm', '--network', "${ComposeProject}_default",
        '-v', "${repoRoot}:/work", '-w', '/work/digitalwallet-stress-test/k6',
        '-e', "PROFILE=$Profile", '-e', 'BASE_URL=http://app1:8080',
        $K6Image, 'run', '--out', "csv=$containerRunDir/k6_raw.csv",
        '--summary-export', "$containerRunDir/k6_summary.json", '--quiet',
        '/work/digitalwallet-stress-test/k6/main.js'
    )
    & docker @dockerArgs 2>&1 | Tee-Object -FilePath (Join-Path $runDir 'k6.log')
    $k6Exit = $LASTEXITCODE
    if ($k6Exit -ne 0) { $script:runFailures.Add("k6 failed (exit=$k6Exit)") }

    $drainWatch = [Diagnostics.Stopwatch]::StartNew()
    $drainStatus = 'PASSED'
    $drainReason = $null
    try {
        Wait-OutboxDrain 120
    }
    catch {
        $drainStatus = 'FAILED'
        $drainReason = $_.Exception.Message
        $script:runFailures.Add($drainReason)
    }
    finally {
        $drainWatch.Stop()
    }

    [void](Invoke-EvidenceStep 'reconciliation command' {
        Invoke-ReconciliationCommand 'run' $baselineId (Join-Path $runDir 'reconciliation-command.log')
    })
    [void](Invoke-EvidenceStep 'ledger reconciliation query' {
        Get-Content (Join-Path $repoRoot 'benchmark\scripts\reconcile.sql') -Raw |
            & docker exec -i c11-mysql sh -c 'mysql -uc11app -p"$MYSQL_PASSWORD" -B digitalwallet_db' |
            Set-Content (Join-Path $runDir 'reconciliation.tsv') -Encoding utf8
        if ($LASTEXITCODE -ne 0) { throw 'query failed' }
    })
    [void](Invoke-EvidenceStep 'Phase 2 verification query' {
        Get-Content (Join-Path $PSScriptRoot 'verify_phase2.sql') -Raw |
            & docker exec -i c11-mysql sh -c 'mysql -uc11app -p"$MYSQL_PASSWORD" -B digitalwallet_db' |
            Set-Content (Join-Path $runDir 'phase2-verification.tsv') -Encoding utf8
        if ($LASTEXITCODE -ne 0) { throw 'query failed' }
    })
    [void](Invoke-EvidenceStep 'application logs' {
        & docker logs --since $metadata.startedAt c11-app-1 2>&1 |
            Set-Content (Join-Path $runDir 'app.log') -Encoding utf8
        if ($LASTEXITCODE -ne 0) { throw 'docker logs failed' }
    })
    [void](Invoke-EvidenceStep 'MySQL logs' {
        & docker logs --since $metadata.startedAt c11-mysql 2>&1 |
            Set-Content (Join-Path $runDir 'mysql.log') -Encoding utf8
        if ($LASTEXITCODE -ne 0) { throw 'docker logs failed' }
    })
    [void](Invoke-EvidenceStep 'sampler shutdown' { Stop-SamplerSafely })

    $manifestPath = Join-Path $runDir 'manifest.json'
    $manifest = [ordered]@{
        runName = $RunName
        sourceSha = $baseSha
        generatedAt = (Get-Date).ToUniversalTime().ToString('o')
        k6ExitCode = $k6Exit
        drain = [ordered]@{
            status = $drainStatus
            timeoutSeconds = 120
            durationMilliseconds = $drainWatch.ElapsedMilliseconds
            reason = $drainReason
        }
        failures = @($script:runFailures)
        evidenceCollectionErrors = @($script:evidenceErrors)
    }
    $manifest | ConvertTo-Json -Depth 8 | Set-Content $manifestPath -Encoding utf8

    $script:summaryExit = 3
    [void](Invoke-EvidenceStep 'summary generation' {
        & python (Join-Path $repoRoot 'benchmark\scripts\summarize_c11.py') `
            --run-dir $runDir --k6-exit $k6Exit --profile $Profile --repo-root $repoRoot `
            --additional-wallets 1 --harness-manifest $manifestPath
        $script:summaryExit = $LASTEXITCODE
        if ($script:summaryExit -notin @(0, 2)) { throw "summarizer failed (exit=$script:summaryExit)" }
    })
    $metadata.completedAt = (Get-Date).ToUniversalTime().ToString('o')
    $metadata.k6ExitCode = $k6Exit
    $metadata.summaryExitCode = $script:summaryExit
    $metadata.drainStatus = $drainStatus
    $metadata.drainDurationMilliseconds = $drainWatch.ElapsedMilliseconds
    $metadata.evidenceCollectionErrors = @($script:evidenceErrors)
    $metadata | ConvertTo-Json -Depth 5 | Set-Content (Join-Path $runDir 'metadata.json') -Encoding utf8
    if ($script:evidenceErrors.Count -gt 0) {
        $script:runFailures.Add("Evidence collection had $($script:evidenceErrors.Count) error(s)")
    }
    if ($script:summaryExit -ne 0 -and $script:runFailures.Count -eq 0) {
        $script:runFailures.Add("Evidence report failed mandatory gates (exit=$($script:summaryExit))")
    }
    if ($script:runFailures.Count -gt 0) { throw $script:runFailures[0] }
}
finally {
    Stop-SamplerSafely
    if (Test-Path -LiteralPath $tokenFile) { Remove-Item -LiteralPath $tokenFile -Force }
    if ($started -and (Test-Path -LiteralPath $envFile)) {
        & docker compose --env-file $envFile -p $ComposeProject -f $composeFile stop 2>$null
    }
    if (Test-Path -LiteralPath $envFile) { Remove-Item -LiteralPath $envFile -Force }
    Pop-Location
}
