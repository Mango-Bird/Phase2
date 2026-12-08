param(
    [string]$Project = 'c12b-handoff',
    [string]$EvidencePath = 'digitalwallet-docs/phase2/evidence/c12-b-operational-verification-r1.json',
    [switch]$KeepResources
)

$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
if ($Project -notmatch '^c12b-[a-z0-9-]+$') {
    throw 'Project must start with c12b- and contain only lowercase letters, digits, or hyphens.'
}

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
$composeFile = Join-Path $PSScriptRoot 'compose.yml'
$snapshotSql = Join-Path $PSScriptRoot 'snapshot.sql'
$evidenceFile = Join-Path $repoRoot $EvidencePath
$sourceSha = (git -C $repoRoot rev-parse HEAD).Trim()
$statusEntries = @(git -C $repoRoot status --porcelain | Where-Object {
    $path = $_.Substring(3).Replace('\\', '/')
    $path -ne $EvidencePath.Replace('\\', '/')
})
if ($statusEntries.Count -gt 0) {
    throw "Operational verification requires committed source; unexpected changes: $statusEntries"
}

$env:C12_SOURCE_SHA = $sourceSha
$env:C12_MYSQL_ROOT_PASSWORD = [Convert]::ToHexString([Security.Cryptography.RandomNumberGenerator]::GetBytes(24)).ToLowerInvariant()
$env:C12_MYSQL_APP_PASSWORD = [Convert]::ToHexString([Security.Cryptography.RandomNumberGenerator]::GetBytes(24)).ToLowerInvariant()
$env:C12_JWT_SECRET = [Convert]::ToHexString([Security.Cryptography.RandomNumberGenerator]::GetBytes(48)).ToLowerInvariant()
$env:C12_SOURCE_APP_PORT = '18120'
$env:C12_SOURCE_MANAGEMENT_PORT = '19120'
$env:C12_RESTORED_APP_PORT = '18121'
$env:C12_RESTORED_MANAGEMENT_PORT = '19121'
$env:C12_WORKER_ENABLED = 'true'

$sourceUrl = "http://127.0.0.1:$($env:C12_SOURCE_APP_PORT)"
$sourceManagement = "http://127.0.0.1:$($env:C12_SOURCE_MANAGEMENT_PORT)"
$restoredUrl = "http://127.0.0.1:$($env:C12_RESTORED_APP_PORT)"
$restoredManagement = "http://127.0.0.1:$($env:C12_RESTORED_MANAGEMENT_PORT)"
$backupPath = Join-Path ([IO.Path]::GetTempPath()) "c12-b-$([guid]::NewGuid().ToString('N')).sql"
$startedAt = (Get-Date).ToUniversalTime()
$result = [ordered]@{
    ticket = 'C12-B'
    sourceSha = $sourceSha
    startedAt = $startedAt.ToString('o')
    environment = [ordered]@{
        dockerServer = (& docker version --format '{{.Server.Version}}').Trim()
        mysqlImage = 'mysql:8.4'
        applicationImage = "phase2-c12-app:$sourceSha"
        topology = 'isolated source and restore MySQL volumes; loopback-only HTTP/management ports'
    }
    checks = [ordered]@{}
    failures = [Collections.Generic.List[string]]::new()
}

function Invoke-Compose([string[]]$Arguments, [switch]$AllowFailure) {
    & docker compose -p $Project -f $composeFile @Arguments
    $exit = $LASTEXITCODE
    if (-not $AllowFailure -and $exit -ne 0) { throw "docker compose failed (exit=$exit): $Arguments" }
    return $exit
}

function Wait-Http([string]$Url, [int]$TimeoutSeconds = 180) {
    $deadline = (Get-Date).AddSeconds($TimeoutSeconds)
    do {
        try {
            $response = Invoke-WebRequest -Uri $Url -TimeoutSec 5 -SkipHttpErrorCheck
            if ($response.StatusCode -ge 200 -and $response.StatusCode -lt 500) { return $response }
        } catch {}
        Start-Sleep -Seconds 2
    } while ((Get-Date) -lt $deadline)
    throw "Timed out waiting for $Url"
}

function Invoke-Json([string]$Method, [string]$Url, [object]$Body, [string]$Token = '',
                     [hashtable]$AdditionalHeaders = @{}) {
    $headers = @{'X-Correlation-ID' = [guid]::NewGuid().ToString()}
    if ($Token) { $headers.Authorization = "Bearer $Token" }
    foreach ($entry in $AdditionalHeaders.GetEnumerator()) { $headers[$entry.Key] = $entry.Value }
    $parameters = @{
        Method = $Method; Uri = $Url; Headers = $headers; TimeoutSec = 30
        ContentType = 'application/json'; SkipHttpErrorCheck = $true
    }
    if ($null -ne $Body) { $parameters.Body = ($Body | ConvertTo-Json -Depth 8 -Compress) }
    $response = Invoke-WebRequest @parameters
    if ($response.StatusCode -lt 200 -or $response.StatusCode -ge 300) {
        throw "HTTP $($response.StatusCode) for $Method ${Url}: $($response.Content)"
    }
    return $response
}

function Login([string]$BaseUrl, [string]$Username, [string]$Password) {
    $response = Invoke-Json POST "$BaseUrl/api/v1/auth/login" @{username=$Username; password=$Password}
    return ($response.Content | ConvertFrom-Json).data.accessToken
}

function Get-DatabaseJson([string]$Service, [string]$Database, [string]$Sql) {
    $output = $Sql | & docker compose -p $Project -f $composeFile exec -T $Service sh -c `
        'exec mysql -uc12app -p"$MYSQL_PASSWORD" -N -B "$MYSQL_DATABASE"'
    if ($LASTEXITCODE -ne 0) { throw "MySQL query failed on $Service/$Database" }
    $line = @($output | Where-Object { -not [string]::IsNullOrWhiteSpace($_) })[-1]
    return $line | ConvertFrom-Json
}

function Get-Snapshot([string]$Service, [string]$Database) {
    return Get-DatabaseJson $Service $Database (Get-Content -LiteralPath $snapshotSql -Raw)
}

function Get-Scalar([string]$Service, [string]$Database, [string]$Sql) {
    $output = $Sql | & docker compose -p $Project -f $composeFile exec -T $Service sh -c `
        'exec mysql -uc12app -p"$MYSQL_PASSWORD" -N -B "$MYSQL_DATABASE"'
    if ($LASTEXITCODE -ne 0) { throw "MySQL scalar query failed on $Service/$Database" }
    return [long](@($output)[-1])
}

function Wait-OutboxDrain([string]$Service, [string]$Database, [int]$TimeoutSeconds = 60) {
    $watch = [Diagnostics.Stopwatch]::StartNew()
    do {
        $remaining = Get-Scalar $Service $Database `
            "SELECT COUNT(*) FROM outbox_events WHERE status IN ('PENDING','CLAIMED');"
        if ($remaining -eq 0) { $watch.Stop(); return $watch.ElapsedMilliseconds }
        Start-Sleep -Milliseconds 250
    } while ($watch.Elapsed.TotalSeconds -lt $TimeoutSeconds)
    throw "Outbox did not drain within $TimeoutSeconds seconds"
}

function Invoke-Reconciliation([string]$Service, [string]$Command, [guid]$BaselineId,
                               [bool]$WritersDrained = $false) {
    $arguments = @('run', '--rm', '-T', '--no-deps', '-e', 'APP_OUTBOX_WORKER_ENABLED=false', $Service,
        '--spring.main.web-application-type=none', "--app.reconciliation.command=$Command",
        "--app.reconciliation.baseline-id=$BaselineId", '--app.reconciliation.batch-size=100')
    if ($Command -eq 'baseline') { $arguments += "--app.reconciliation.writers-drained=$($WritersDrained.ToString().ToLowerInvariant())" }
    if ($Command -eq 'run') { $arguments += '--app.reconciliation.max-findings=1000' }
    $output = & docker compose -p $Project -f $composeFile @arguments 2>&1
    if ($LASTEXITCODE -ne 0) { throw "Reconciliation $Command command failed" }
    $jsonLine = @($output | ForEach-Object { "$_" } | Where-Object { $_ -match '^\{.*\}$' })[-1]
    return $jsonLine | ConvertFrom-Json
}

try {
    if ((& docker ps -a --filter "label=com.docker.compose.project=$Project" --format '{{.ID}}')) {
        throw "Refusing to reuse Docker resources for project $Project"
    }

    Invoke-Compose @('up','-d','--build','source-db','source-app') | Out-Null
    Wait-Http "$sourceUrl/v3/api-docs" | Out-Null
    $result.checks.cleanDeployment = 'PASS'

    $password = 'C12Demo!2026'
    foreach ($user in @(
        @{username='c12alice'; fullName='C12 Alice'; email='c12alice@example.invalid'},
        @{username='c12bob'; fullName='C12 Bob'; email='c12bob@example.invalid'})) {
        Invoke-Json POST "$sourceUrl/api/v1/auth/register" ($user + @{password=$password}) | Out-Null
    }
    $aliceToken = Login $sourceUrl 'c12alice' $password
    $bobToken = Login $sourceUrl 'c12bob' $password
    $aliceWallet = (Invoke-Json GET "$sourceUrl/api/v1/wallets/me" $null $aliceToken).Content | ConvertFrom-Json
    $bobWallet = (Invoke-Json GET "$sourceUrl/api/v1/wallets/me" $null $bobToken).Content | ConvertFrom-Json
    $aliceBank = ((Invoke-Json POST "$sourceUrl/api/v1/linked-banks" @{
        bankCode='C12'; bankName='C12 simulated bank'; accountNumber='111122223333'; holderName='C12 Alice'
    } $aliceToken).Content | ConvertFrom-Json).data.id
    $bobBank = ((Invoke-Json POST "$sourceUrl/api/v1/linked-banks" @{
        bankCode='C12'; bankName='C12 simulated bank'; accountNumber='444455556666'; holderName='C12 Bob'
    } $bobToken).Content | ConvertFrom-Json).data.id

    $topupBody = @{linkedBankAccountId=$aliceBank; amount=1000; description='C12 seed topup'}
    $topup = Invoke-Json POST "$sourceUrl/api/v1/transactions/topup" $topupBody $aliceToken `
        @{'Idempotency-Key'='c12-alice-topup-1'}
    Invoke-Json POST "$sourceUrl/api/v1/transactions/topup" `
        @{linkedBankAccountId=$bobBank; amount=500; description='C12 seed topup'} $bobToken `
        @{'Idempotency-Key'='c12-bob-topup-1'} | Out-Null
    Wait-OutboxDrain 'source-db' 'digitalwallet_source' | Out-Null

    $baselineId = [guid]::NewGuid()
    $baseline = Invoke-Reconciliation 'source-app' 'baseline' $baselineId $true
    if ($baseline.baselineId -ne $baselineId.ToString() -or $null -eq $baseline.capturedAt `
            -or [long]$baseline.walletCount -ne 2) {
        throw 'Baseline capture report is incomplete or does not match the requested baseline'
    }

    Invoke-Json POST "$sourceUrl/api/v1/transactions/transfer" `
        @{targetWalletNumber=$bobWallet.data.walletNumber; amount=100; description='C12 transfer'} $aliceToken `
        @{'Idempotency-Key'='c12-transfer-1'} | Out-Null
    Invoke-Json POST "$sourceUrl/api/v1/transactions/withdraw" `
        @{linkedBankAccountId=$bobBank; amount=50; description='C12 withdraw'} $bobToken `
        @{'Idempotency-Key'='c12-withdraw-1'} | Out-Null
    $replay = Invoke-Json POST "$sourceUrl/api/v1/transactions/topup" $topupBody $aliceToken `
        @{'Idempotency-Key'='c12-alice-topup-1'}
    if ($replay.Content -ne $topup.Content) { throw 'Idempotent replay response changed before backup' }

    Invoke-Compose @('stop','source-app') | Out-Null
    $env:C12_WORKER_ENABLED = 'false'
    Invoke-Compose @('up','-d','source-app') | Out-Null
    Wait-Http "$sourceUrl/v3/api-docs" | Out-Null
    $aliceToken = Login $sourceUrl 'c12alice' $password
    Invoke-Json POST "$sourceUrl/api/v1/transactions/topup" `
        @{linkedBankAccountId=$aliceBank; amount=25; description='C12 worker outage'} $aliceToken `
        @{'Idempotency-Key'='c12-worker-outage-1'} | Out-Null
    $pendingDuringOutage = Get-Scalar 'source-db' 'digitalwallet_source' `
        "SELECT COUNT(*) FROM outbox_events WHERE status='PENDING';"
    if ($pendingDuringOutage -lt 1) { throw 'Worker-disabled payment did not leave a durable PENDING event' }
    Invoke-Compose @('stop','source-app') | Out-Null
    $env:C12_WORKER_ENABLED = 'true'
    Invoke-Compose @('up','-d','source-app') | Out-Null
    Wait-Http "$sourceUrl/v3/api-docs" | Out-Null
    $recoveryMs = Wait-OutboxDrain 'source-db' 'digitalwallet_source'
    $result.checks.workerRecovery = [ordered]@{status='PASS'; pendingDuringOutage=$pendingDuringOutage; drainMilliseconds=$recoveryMs}

    $healthyReconciliation = Invoke-Reconciliation 'source-app' 'run' $baselineId
    if ($healthyReconciliation.status -ne 'COMPLETED' -or $healthyReconciliation.findingCount -ne 0) {
        throw 'Healthy reconciliation did not complete with zero findings'
    }
    $sourceSnapshot = Get-Snapshot 'source-db' 'digitalwallet_source'
    if ($sourceSnapshot.outbox -ne $sourceSnapshot.outboxDone -or $sourceSnapshot.outboxDead -ne 0 `
            -or $sourceSnapshot.duplicateNotifications -ne 0) {
        throw 'Source outbox/inbox completeness gate failed'
    }

    $aliceToken = Login $sourceUrl 'c12alice' $password
    if ((Invoke-WebRequest -Uri "$sourceManagement/actuator/health/liveness" -SkipHttpErrorCheck).StatusCode -ne 200) {
        throw 'Source liveness failed'
    }
    if ((Invoke-WebRequest -Uri "$sourceManagement/actuator/health/readiness" -SkipHttpErrorCheck).StatusCode -ne 200) {
        throw 'Source readiness failed'
    }
    $metrics = Invoke-WebRequest -Uri "$sourceManagement/actuator/prometheus" `
        -Headers @{Authorization="Bearer $aliceToken"} -SkipHttpErrorCheck
    if ($metrics.StatusCode -ne 200 -or $metrics.Content -notmatch 'digitalwallet_outbox_events') {
        throw 'Authenticated Prometheus smoke failed'
    }
    $result.checks.monitoring = 'PASS'

    Invoke-Compose @('stop','source-app') | Out-Null
    $backupWatch = [Diagnostics.Stopwatch]::StartNew()
    & docker compose -p $Project -f $composeFile exec -T source-db sh -c `
        'exec mysqldump -uc12app -p"$MYSQL_PASSWORD" --single-transaction --routines --triggers --events --hex-blob --no-tablespaces "$MYSQL_DATABASE"' `
        > $backupPath
    if ($LASTEXITCODE -ne 0) { throw 'mysqldump failed' }
    $backupWatch.Stop()
    $backupBytes = (Get-Item -LiteralPath $backupPath).Length
    $backupSha = (Get-FileHash -LiteralPath $backupPath -Algorithm SHA256).Hash.ToLowerInvariant()

    $restoreWatch = [Diagnostics.Stopwatch]::StartNew()
    Invoke-Compose @('up','-d','--wait','restored-db') | Out-Null
    Get-Content -LiteralPath $backupPath -Raw | & docker compose -p $Project -f $composeFile exec -T restored-db sh -c `
        'exec mysql -uc12app -p"$MYSQL_PASSWORD" "$MYSQL_DATABASE"'
    if ($LASTEXITCODE -ne 0) { throw 'Restore import failed' }
    Invoke-Compose @('up','-d','restored-app') | Out-Null
    Wait-Http "$restoredUrl/v3/api-docs" | Out-Null
    $restoreWatch.Stop()

    $restoredSnapshot = Get-Snapshot 'restored-db' 'digitalwallet_restored'
    $properties = @('users','wallets','walletBalanceSum','linkedBanks','transactions','transactionAmountSum',
        'idempotency','outbox','outboxDone','outboxDead','notifications','duplicateNotifications',
        'reconciliationBaselines','reconciliationRuns','reconciliationFindings','flywayVersions')
    foreach ($property in $properties) {
        if ($sourceSnapshot.$property -ne $restoredSnapshot.$property) {
            throw "Snapshot mismatch after restore: $property"
        }
    }

    $restoredAliceToken = Login $restoredUrl 'c12alice' $password
    $beforeReplayTransactions = Get-Scalar 'restored-db' 'digitalwallet_restored' 'SELECT COUNT(*) FROM transactions;'
    $restoredReplay = Invoke-Json POST "$restoredUrl/api/v1/transactions/topup" $topupBody $restoredAliceToken `
        @{'Idempotency-Key'='c12-alice-topup-1'}
    $afterReplayTransactions = Get-Scalar 'restored-db' 'digitalwallet_restored' 'SELECT COUNT(*) FROM transactions;'
    if ($restoredReplay.Content -ne $topup.Content -or $beforeReplayTransactions -ne $afterReplayTransactions) {
        throw 'Idempotency preservation after restore failed'
    }
    Invoke-Json GET "$restoredUrl/api/v2/transactions?limit=100" $null $restoredAliceToken | Out-Null
    Invoke-Json GET "$restoredUrl/api/v2/notifications?limit=100" $null $restoredAliceToken | Out-Null
    $restoredHealthy = Invoke-Reconciliation 'restored-app' 'run' $baselineId
    if ($restoredHealthy.status -ne 'COMPLETED' -or $restoredHealthy.findingCount -ne 0) {
        throw 'Restored healthy reconciliation failed'
    }

    'UPDATE wallets SET balance=balance+7 WHERE id=(SELECT wallet_id FROM reconciliation_openings WHERE baseline_id=' +
        "'$baselineId' ORDER BY wallet_id LIMIT 1);" | `
        & docker compose -p $Project -f $composeFile exec -T restored-db sh -c `
            'exec mysql -uc12app -p"$MYSQL_PASSWORD" "$MYSQL_DATABASE"'
    if ($LASTEXITCODE -ne 0) { throw 'Test-only discrepancy seed failed' }
    $discrepancy = Invoke-Reconciliation 'restored-app' 'run' $baselineId
    if ($discrepancy.status -ne 'COMPLETED' -or $discrepancy.findingCount -lt 1) {
        throw 'Reconciliation did not detect the test-only discrepancy'
    }

    $result.checks.migrationValidation = [ordered]@{status='PASS'; versions=$restoredSnapshot.flywayVersions}
    $result.checks.backupRestore = [ordered]@{
        status='PASS'; bytes=$backupBytes; sha256=$backupSha
        backupDurationMilliseconds=$backupWatch.ElapsedMilliseconds
        restoreAndStartupDurationMilliseconds=$restoreWatch.ElapsedMilliseconds
    }
    $result.checks.dataPreservation = [ordered]@{status='PASS'; before=$sourceSnapshot; after=$restoredSnapshot}
    $result.checks.postRestoreSmoke = 'PASS'
    $result.checks.idempotencyAfterRestore = [ordered]@{status='PASS'; transactionCount=$afterReplayTransactions}
    $result.checks.reconciliation = [ordered]@{
        healthyStatus=$restoredHealthy.status; healthyFindings=$restoredHealthy.findingCount
        discrepancyStatus=$discrepancy.status; discrepancyFindings=$discrepancy.findingCount
    }
    $result.checks.deadReplay = [ordered]@{
        status='VERIFIED_BY_C07_INTEGRATION_GATE'
        limitation='No approved production CLI/HTTP adapter exists; direct SQL replay is forbidden.'
        test='OutboxWorkerInboxIntegrationTest.poisonMovesToDeadDoesNotBlockValidEventAndConcurrentAdminReplayIsAuditedOnce'
    }
}
catch {
    $result.failures.Add($_.Exception.Message)
    throw
}
finally {
    $result.completedAt = (Get-Date).ToUniversalTime().ToString('o')
    $result.mandatoryPassed = ($result.failures.Count -eq 0)
    $directory = Split-Path -Parent $evidenceFile
    if (-not (Test-Path -LiteralPath $directory)) { New-Item -ItemType Directory -Path $directory -Force | Out-Null }
    $result | ConvertTo-Json -Depth 12 | Set-Content -LiteralPath $evidenceFile -Encoding utf8
    if (-not $KeepResources) { Invoke-Compose @('down','--volumes','--remove-orphans') -AllowFailure | Out-Null }
    if (Test-Path -LiteralPath $backupPath) { Remove-Item -LiteralPath $backupPath -Force }
    Remove-Item Env:C12_MYSQL_ROOT_PASSWORD,Env:C12_MYSQL_APP_PASSWORD,Env:C12_JWT_SECRET -ErrorAction SilentlyContinue
}
