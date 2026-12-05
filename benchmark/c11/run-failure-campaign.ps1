param(
    [switch]$Official
)

$ErrorActionPreference = 'Stop'
$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
$systemRoot = Join-Path $repoRoot 'digitalwallet-system'
$evidenceDir = Join-Path $repoRoot 'benchmark\evidence\C11-B\failure-campaign'
if (Test-Path -LiteralPath $evidenceDir) {
    throw "Failure-campaign evidence already exists; refusing overwrite: $evidenceDir"
}
if ($Official -and (git -C $repoRoot status --porcelain)) {
    throw 'Official failure evidence requires a clean committed worktree.'
}
New-Item -ItemType Directory -Path $evidenceDir | Out-Null

function Save-JunitSummary([string]$Name, [int]$ExitCode) {
    & python (Join-Path $repoRoot 'benchmark\scripts\junit_evidence.py') `
        --results-dir (Join-Path $systemRoot 'build\test-results\test') `
        --output (Join-Path $evidenceDir "$Name-summary.json") `
        --command-exit $ExitCode --suite $Name
    if ($LASTEXITCODE -ne 0) { throw "$Name JUnit evidence gate failed" }
}

Push-Location $systemRoot
try {
    $sha = (git -C $repoRoot rev-parse HEAD).Trim()
    $started = (Get-Date).ToUniversalTime()
    $targets = @(
        'sa.uet.digitalwallet_system.payment.PaymentIdempotencyIntegrationTest',
        'sa.uet.digitalwallet_system.payment.MoneyConcurrencyIntegrationTest',
        'sa.uet.digitalwallet_system.payment.PaymentOutboxIntegrationTest',
        'sa.uet.digitalwallet_system.platform.outbox.OutboxWorkerInboxIntegrationTest',
        'sa.uet.digitalwallet_system.platform.outbox.TwoApplicationWorkerIntegrationTest',
        'sa.uet.digitalwallet_system.platform.outbox.C07OutageRecoveryAcceptanceTest',
        'sa.uet.digitalwallet_system.reconciliation.ReconciliationIntegrationTest',
        'sa.uet.digitalwallet_system.architecture.ModuleArchitectureTest',
        'sa.uet.digitalwallet_system.architecture.ArchitectureRuleProofTest',
        'sa.uet.digitalwallet_system.payment.PaymentSecurityObservabilityIntegrationTest',
        'sa.uet.digitalwallet_system.platform.observability.ManagementObservabilityIntegrationTest'
    )
    $arguments = @('test', '--no-daemon', '--stacktrace', '--rerun-tasks')
    foreach ($target in $targets) { $arguments += @('--tests', $target) }
    & .\gradlew.bat @arguments 2>&1 | Tee-Object -FilePath (Join-Path $evidenceDir 'targeted.log')
    $targetedExit = $LASTEXITCODE
    Save-JunitSummary 'targeted' $targetedExit

    & .\gradlew.bat clean build --no-daemon --stacktrace 2>&1 |
        Tee-Object -FilePath (Join-Path $evidenceDir 'full-backend.log')
    $fullExit = $LASTEXITCODE
    Save-JunitSummary 'full-backend' $fullExit

    $manifest = [ordered]@{
        generatedAt = (Get-Date).ToUniversalTime().ToString('o')
        sourceSha = $sha
        official = [bool]$Official
        startedAt = $started.ToString('o')
        completedAt = (Get-Date).ToUniversalTime().ToString('o')
        java = (& java -version 2>&1 | Select-Object -First 1)
        dockerServer = (& docker version --format '{{.Server.Version}}').Trim()
        mysql = 'Testcontainers MySQL 8.4.13 as pinned by integration harnesses'
        targetedClasses = $targets
        targetedExitCode = $targetedExit
        fullBackendExitCode = $fullExit
    }
    $manifest | ConvertTo-Json -Depth 5 |
        Set-Content (Join-Path $evidenceDir 'manifest.json') -Encoding utf8
    if ($targetedExit -ne 0 -or $fullExit -ne 0) { throw 'Failure campaign did not pass' }
}
finally {
    Pop-Location
}
