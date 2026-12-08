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

function Save-JunitSummary([string]$Name, [int]$ExitCode, [string[]]$ExpectedSuites = @()) {
    $arguments = @(
        (Join-Path $repoRoot 'benchmark\scripts\junit_evidence.py'),
        '--results-dir', (Join-Path $systemRoot 'build\test-results\test'),
        '--output', (Join-Path $evidenceDir "$Name-summary.json"),
        '--command-exit', $ExitCode, '--suite', $Name
    )
    foreach ($suite in $ExpectedSuites) { $arguments += @('--expected-suite', $suite) }
    & python @arguments
    return $LASTEXITCODE
}

$sha = (git -C $repoRoot rev-parse HEAD).Trim()
$started = (Get-Date).ToUniversalTime()
$targetedExit = -1
$targetedSummaryExit = -1
$fullExit = -1
$fullSummaryExit = -1
$cleanTestExit = -1
$campaignErrors = [System.Collections.Generic.List[string]]::new()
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

function Write-CampaignManifest {
    $javaVersion = 'unavailable'
    $dockerVersion = 'unavailable'
    try { $javaVersion = (& java -version 2>&1 | Select-Object -First 1) } catch {}
    try { $dockerVersion = (& docker version --format '{{.Server.Version}}').Trim() } catch {}
    $manifest = [ordered]@{
        generatedAt = (Get-Date).ToUniversalTime().ToString('o')
        sourceSha = $sha
        official = [bool]$Official
        startedAt = $started.ToString('o')
        completedAt = (Get-Date).ToUniversalTime().ToString('o')
        java = $javaVersion
        dockerServer = $dockerVersion
        mysql = 'Testcontainers MySQL 8.4.13 as pinned by integration harnesses'
        targetedClasses = $targets
        cleanTestExitCode = $cleanTestExit
        targetedExitCode = $targetedExit
        targetedSummaryExitCode = $targetedSummaryExit
        fullBackendExitCode = $fullExit
        fullBackendSummaryExitCode = $fullSummaryExit
        evidenceCollectionErrors = @($campaignErrors)
        mandatoryPassed = ($targetedExit -eq 0 -and $targetedSummaryExit -eq 0 `
            -and $fullExit -eq 0 -and $fullSummaryExit -eq 0 -and $campaignErrors.Count -eq 0)
    }
    $manifest | ConvertTo-Json -Depth 6 |
        Set-Content (Join-Path $evidenceDir 'manifest.json') -Encoding utf8
}

Push-Location $systemRoot
try {
    & .\gradlew.bat cleanTest --no-daemon --stacktrace 2>&1 |
        Tee-Object -FilePath (Join-Path $evidenceDir 'clean-test.log')
    $cleanTestExit = $LASTEXITCODE
    if ($cleanTestExit -ne 0) {
        $campaignErrors.Add("cleanTest failed (exit=$cleanTestExit)")
        throw 'Cannot isolate targeted JUnit reports'
    }
    $arguments = @('test', '--no-daemon', '--stacktrace', '--rerun-tasks')
    foreach ($target in $targets) { $arguments += @('--tests', $target) }
    & .\gradlew.bat @arguments 2>&1 | Tee-Object -FilePath (Join-Path $evidenceDir 'targeted.log')
    $targetedExit = $LASTEXITCODE
    $targetedSummaryExit = Save-JunitSummary 'targeted' $targetedExit $targets
    Write-CampaignManifest
    if ($targetedExit -ne 0 -or $targetedSummaryExit -ne 0) {
        throw 'Targeted failure campaign did not pass'
    }

    & .\gradlew.bat clean build --no-daemon --stacktrace 2>&1 |
        Tee-Object -FilePath (Join-Path $evidenceDir 'full-backend.log')
    $fullExit = $LASTEXITCODE
    $fullSummaryExit = Save-JunitSummary 'full-backend' $fullExit
    Write-CampaignManifest
    if ($fullExit -ne 0 -or $fullSummaryExit -ne 0) { throw 'Failure campaign did not pass' }
}
catch {
    if ($campaignErrors.Count -eq 0) { $campaignErrors.Add($_.Exception.Message) }
    Write-CampaignManifest
    throw
}
finally {
    Pop-Location
}
