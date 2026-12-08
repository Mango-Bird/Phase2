param(
    [string]$Project = 'c12b-handoff',
    [string]$EvidencePath = 'digitalwallet-docs/phase2/evidence/c12-b-operational-verification-r4.json',
    [switch]$KeepResources
)

$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
. (Join-Path $PSScriptRoot 'VerificationSupport.ps1')
if ($Project -notmatch '^c12b-[a-z0-9-]+$') {
    throw 'Project must start with c12b- and contain only lowercase letters, digits, or hyphens.'
}

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
$composeFile = Join-Path $PSScriptRoot 'compose.yml'
$snapshotSql = Join-Path $PSScriptRoot 'snapshot.sql'
$backupScript = Join-Path $PSScriptRoot 'backup-compose-mysql.ps1'
$restoreScript = Join-Path $PSScriptRoot 'restore-compose-mysql.ps1'
$rootComposeVerificationScript = Join-Path $PSScriptRoot 'verify-root-compose.ps1'
$resolvedEvidence = Resolve-C12EvidencePath $repoRoot $EvidencePath
$evidenceFile = $resolvedEvidence.FullPath
$normalizedEvidencePath = $resolvedEvidence.RepositoryRelativePath
$sourceSha = (git -C $repoRoot rev-parse HEAD).Trim()
$statusEntries = @(Get-C12UnexpectedStatusEntries @(git -C $repoRoot status --porcelain) $normalizedEvidencePath)
if ($statusEntries.Count -gt 0) {
    throw "Operational verification requires committed source; unexpected changes: $statusEntries"
}

$env:C12_SOURCE_SHA = $sourceSha
$env:C12_MYSQL_ROOT_PASSWORD = New-C12SecureHex 24
$env:C12_MYSQL_APP_PASSWORD = New-C12SecureHex 24
$env:C12_JWT_SECRET = New-C12SecureHex 48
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
$invalidBackupPath = "$backupPath.invalid"
$invalidRestorePath = "$backupPath.invalid-restore"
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
        powerShellVersion = $PSVersionTable.PSVersion.ToString()
        powerShellEdition = $PSVersionTable.PSEdition
        dotNetRuntime = [Environment]::Version.ToString()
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
    $lastFailure = 'no response'
    do {
        try {
            $response = Invoke-C12HttpRequest -Uri $Url -TimeoutSec 5
            if ($response.StatusCode -ge 200 -and $response.StatusCode -lt 500) { return $response }
            $lastFailure = "HTTP $($response.StatusCode)"
        } catch { $lastFailure = $_.Exception.Message }
        Start-Sleep -Seconds 2
    } while ((Get-Date) -lt $deadline)
    throw "Timed out waiting for ${Url}: $lastFailure"
}

function Invoke-Json([string]$Method, [string]$Url, [object]$Body, [string]$Token = '',
                     [hashtable]$AdditionalHeaders = @{}) {
    $headers = @{'X-Correlation-ID' = [guid]::NewGuid().ToString()}
    if ($Token) { $headers.Authorization = "Bearer $Token" }
    foreach ($entry in $AdditionalHeaders.GetEnumerator()) { $headers[$entry.Key] = $entry.Value }
    $jsonBody = if ($null -ne $Body) { $Body | ConvertTo-Json -Depth 8 -Compress } else { $null }
    $response = Invoke-C12HttpRequest -Method $Method -Uri $Url -Headers $headers -Body $jsonBody `
        -ContentType 'application/json' -TimeoutSec 30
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
    $output = $Sql | & docker compose -p $Project -f $composeFile exec -T $Service sh -c @'
set -eu
umask 077
cfg="$(mktemp)"
trap 'rm -f "$cfg"' EXIT
printf '[client]\nuser=%s\npassword=%s\n' "$MYSQL_USER" "$MYSQL_PASSWORD" > "$cfg"
mysql --defaults-extra-file="$cfg" -N -B "$MYSQL_DATABASE"
'@
    if ($LASTEXITCODE -ne 0) { throw "MySQL query failed on $Service/$Database" }
    $line = @($output | Where-Object { -not [string]::IsNullOrWhiteSpace($_) })[-1]
    return $line | ConvertFrom-Json
}

function Get-Snapshot([string]$Service, [string]$Database) {
    return Get-DatabaseJson $Service $Database (Get-Content -LiteralPath $snapshotSql -Raw)
}

function Get-Scalar([string]$Service, [string]$Database, [string]$Sql) {
    $output = $Sql | & docker compose -p $Project -f $composeFile exec -T $Service sh -c @'
set -eu
umask 077
cfg="$(mktemp)"
trap 'rm -f "$cfg"' EXIT
printf '[client]\nuser=%s\npassword=%s\n' "$MYSQL_USER" "$MYSQL_PASSWORD" > "$cfg"
mysql --defaults-extra-file="$cfg" -N -B "$MYSQL_DATABASE"
'@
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
    $previousErrorAction = $ErrorActionPreference
    try {
        # Windows PowerShell 5.1 wraps redirected native stderr as NativeCommandError. Docker writes
        # normal progress there, so capture it under Continue and decide success by the native code.
        $ErrorActionPreference = 'Continue'
        $output = & docker compose -p $Project -f $composeFile @arguments 2>&1
        $nativeExitCode = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $previousErrorAction
    }
    if ($nativeExitCode -ne 0) { throw "Reconciliation $Command command failed (exit=$nativeExitCode)" }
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

    $unicodeDescription = 'C12 Unicode Đặng'
    $unicodeHex = ([BitConverter]::ToString([Text.Encoding]::UTF8.GetBytes($unicodeDescription))).Replace('-', '')
    $topupBody = @{linkedBankAccountId=$aliceBank; amount=1000; description=$unicodeDescription}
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
    if ((Invoke-C12HttpRequest -Uri "$sourceManagement/actuator/health/liveness").StatusCode -ne 200) {
        throw 'Source liveness failed'
    }
    if ((Invoke-C12HttpRequest -Uri "$sourceManagement/actuator/health/readiness").StatusCode -ne 200) {
        throw 'Source readiness failed'
    }
    $unauthenticatedMetrics = Invoke-C12HttpRequest -Uri "$sourceManagement/actuator/prometheus"
    if ($unauthenticatedMetrics.StatusCode -ne 401 -and $unauthenticatedMetrics.StatusCode -ne 403) {
        throw "Unauthenticated Prometheus returned unexpected HTTP $($unauthenticatedMetrics.StatusCode)"
    }
    $metrics = Invoke-C12HttpRequest -Uri "$sourceManagement/actuator/prometheus" `
        -Headers @{Authorization="Bearer $aliceToken"}
    if ($metrics.StatusCode -ne 200 -or $metrics.Content -notmatch 'digitalwallet_outbox_events') {
        throw 'Authenticated Prometheus smoke failed'
    }
    $managementPort = (& docker compose -p $Project -f $composeFile port source-app 9091).Trim()
    $managementAddress = (& docker compose -p $Project -f $composeFile exec -T source-app printenv MANAGEMENT_SERVER_ADDRESS).Trim()
    if ($LASTEXITCODE -ne 0 -or $managementAddress -ne '0.0.0.0' -or
            $managementPort -notmatch '^127\.0\.0\.1:' -or $managementPort -match '^(0\.0\.0\.0|\[::\]):') {
        throw "Unsafe or ineffective management binding: address=$managementAddress port=$managementPort"
    }
    $result.checks.monitoring = [ordered]@{
        status='PASS'; unauthenticatedPrometheusStatus=$unauthenticatedMetrics.StatusCode
        containerAddress=$managementAddress; hostBinding=$managementPort
    }

    Invoke-Compose @('stop','source-app') | Out-Null
    $backupWatch = [Diagnostics.Stopwatch]::StartNew()
    $dumpFailureRejected = $false
    try {
        & $backupScript -ComposeFile $composeFile -Project $Project -Service source-db `
            -Database 'c12_database_that_does_not_exist' -OutputPath $invalidBackupPath | Out-Null
    } catch { $dumpFailureRejected = $true }
    if (-not $dumpFailureRejected -or (Test-Path -LiteralPath $invalidBackupPath)) {
        throw 'Failed mysqldump was not rejected atomically'
    }
    $backupInfo = & $backupScript -ComposeFile $composeFile -Project $Project -Service source-db `
        -Database 'digitalwallet_source' -OutputPath $backupPath
    $backupWatch.Stop()
    $backupBytes = $backupInfo.Bytes
    $backupSha = $backupInfo.Sha256

    $restoreWatch = [Diagnostics.Stopwatch]::StartNew()
    Invoke-Compose @('up','-d','--wait','restored-db') | Out-Null
    $checksumFailureRejected = $false
    try {
        & $restoreScript -ComposeFile $composeFile -Project $Project -Service restored-db `
            -Database 'digitalwallet_restored' -BackupPath $backupPath -ExpectedSha256 ('0' * 64) | Out-Null
    } catch { $checksumFailureRejected = $true }
    if (-not $checksumFailureRejected) { throw 'Restore accepted a checksum mismatch' }
    [IO.File]::WriteAllBytes($invalidRestorePath, [Text.Encoding]::ASCII.GetBytes('THIS IS NOT VALID SQL;'))
    $invalidRestoreSha = Get-C12FileSha256 $invalidRestorePath
    $restoreFailureRejected = $false
    try {
        & $restoreScript -ComposeFile $composeFile -Project $Project -Service restored-db `
            -Database 'digitalwallet_restored' -BackupPath $invalidRestorePath -ExpectedSha256 $invalidRestoreSha | Out-Null
    } catch { $restoreFailureRejected = $true }
    if (-not $restoreFailureRejected) { throw 'Invalid SQL restore was not rejected' }
    & $restoreScript -ComposeFile $composeFile -Project $Project -Service restored-db `
        -Database 'digitalwallet_restored' -BackupPath $backupPath -ExpectedSha256 $backupSha | Out-Null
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
    $restoredUnicode = Get-Scalar 'restored-db' 'digitalwallet_restored' `
        "SELECT COUNT(*) FROM transactions WHERE HEX(description)='$unicodeHex';"
    if ($restoredUnicode -lt 1) { throw 'Unicode transaction data was not preserved after restore' }
    $blobColumns = Get-Scalar 'restored-db' 'digitalwallet_restored' `
        "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND data_type IN ('tinyblob','blob','mediumblob','longblob','binary','varbinary');"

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
        & docker compose -p $Project -f $composeFile exec -T restored-db sh -c @'
set -eu
umask 077
cfg="$(mktemp)"
trap 'rm -f "$cfg"' EXIT
printf '[client]\nuser=%s\npassword=%s\n' "$MYSQL_USER" "$MYSQL_PASSWORD" > "$cfg"
mysql --defaults-extra-file="$cfg" "$MYSQL_DATABASE"
'@
    if ($LASTEXITCODE -ne 0) { throw 'Test-only discrepancy seed failed' }
    $discrepancy = Invoke-Reconciliation 'restored-app' 'run' $baselineId
    if ($discrepancy.status -ne 'COMPLETED' -or $discrepancy.findingCount -lt 1) {
        throw 'Reconciliation did not detect the test-only discrepancy'
    }

    $rootVerificationOutput = & $rootComposeVerificationScript -ProjectPrefix "$Project-root"
    $rootVerificationJson = @($rootVerificationOutput | ForEach-Object { "$_" } |
        Where-Object { $_ -match '^\{.*\}$' })[-1]
    $rootVerification = $rootVerificationJson | ConvertFrom-Json
    if ($rootVerification.status -ne 'PASS') { throw 'Root Compose verification did not pass' }

    $result.checks.migrationValidation = [ordered]@{status='PASS'; versions=$restoredSnapshot.flywayVersions}
    $result.checks.backupRestore = [ordered]@{
        status='PASS'; bytes=$backupBytes; sha256=$backupSha; utf16Bom=$false
        backupDurationMilliseconds=$backupWatch.ElapsedMilliseconds
        restoreAndStartupDurationMilliseconds=$restoreWatch.ElapsedMilliseconds
        dumpFailureRejected=$dumpFailureRejected; checksumFailureRejected=$checksumFailureRejected
        restoreFailureRejected=$restoreFailureRejected; unicodeRowsPreserved=$restoredUnicode
        binaryColumnCoverage=$(if ($blobColumns -eq 0) {'NOT_APPLICABLE_NO_BINARY_COLUMNS'} else {"PRESENT_$blobColumns"})
    }
    $result.checks.dataPreservation = [ordered]@{status='PASS'; before=$sourceSnapshot; after=$restoredSnapshot}
    $result.checks.postRestoreSmoke = 'PASS'
    $result.checks.idempotencyAfterRestore = [ordered]@{status='PASS'; transactionCount=$afterReplayTransactions}
    $result.checks.reconciliation = [ordered]@{
        healthyStatus=$restoredHealthy.status; healthyFindings=$restoredHealthy.findingCount
        discrepancyStatus=$discrepancy.status; discrepancyFindings=$discrepancy.findingCount
    }
    $result.checks.rootCompose = $rootVerification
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
    if (Test-Path -LiteralPath $invalidBackupPath) { Remove-Item -LiteralPath $invalidBackupPath -Force }
    if (Test-Path -LiteralPath $invalidRestorePath) { Remove-Item -LiteralPath $invalidRestorePath -Force }
    Remove-Item Env:C12_MYSQL_ROOT_PASSWORD,Env:C12_MYSQL_APP_PASSWORD,Env:C12_JWT_SECRET -ErrorAction SilentlyContinue
}
