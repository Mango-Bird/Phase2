param(
    [string]$ProjectPrefix = 'c12b-root-review',
    [string]$RootComposeFile = (Join-Path (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path 'docker-compose.yml')
)

$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
. (Join-Path $PSScriptRoot 'VerificationSupport.ps1')

if ($ProjectPrefix -notmatch '^c12b-[a-z0-9-]+$') { throw 'ProjectPrefix must be an isolated c12b-* name.' }
$compose = [IO.Path]::GetFullPath($RootComposeFile)
$sourceProject = "$ProjectPrefix-source"
$restoreProject = "$ProjectPrefix-restore"
$tempRoot = Join-Path ([IO.Path]::GetTempPath()) "$ProjectPrefix-$([guid]::NewGuid().ToString('N'))"
$sourceEnv = Join-Path $tempRoot 'source.env'
$restoreEnv = Join-Path $tempRoot 'restore.env'
$backup = Join-Path $tempRoot 'root-compose.sql'
$backupScript = Join-Path $PSScriptRoot 'backup-compose-mysql.ps1'
$restoreScript = Join-Path $PSScriptRoot 'restore-compose-mysql.ps1'
$database = 'digitalwallet_root_review'

function Write-EnvironmentFile([string]$Path, [int]$AppPort, [int]$ManagementPort, [int]$MySqlPort) {
    $rootPassword = New-C12SecureHex 24
    $appPassword = New-C12SecureHex 24
    $jwt = New-C12SecureHex 48
    $content = @(
        "MYSQL_ROOT_PASSWORD=$rootPassword", "MYSQL_DATABASE=$database", 'MYSQL_USER=c12app',
        "MYSQL_PASSWORD=$appPassword", 'SPRING_DATASOURCE_USERNAME=c12app',
        "SPRING_DATASOURCE_PASSWORD=$appPassword", "APP_JWT_SECRET=$jwt",
        'APP_JWT_EXPIRATION_MS=3600000', "APP_HOST_PORT=$AppPort",
        "MANAGEMENT_HOST_PORT=$ManagementPort", "MYSQL_HOST_PORT=$MySqlPort",
        'APP_OUTBOX_WORKER_ENABLED=false', 'DB_MAX_POOL_SIZE=10'
    ) -join "`n"
    [IO.File]::WriteAllText($Path, $content + "`n", (New-Object Text.UTF8Encoding($false)))
}

function Invoke-RootCompose([string]$Project, [string]$EnvironmentFile, [string[]]$Arguments,
                            [switch]$AllowFailure) {
    $previous = $env:COMPOSE_ENV_FILE
    try {
        $env:COMPOSE_ENV_FILE = $EnvironmentFile.Replace('\', '/')
        & docker compose --env-file $EnvironmentFile -p $Project -f $compose @Arguments
        $exit = $LASTEXITCODE
        if (-not $AllowFailure -and $exit -ne 0) { throw "Root Compose failed (exit=$exit): $Arguments" }
        return $exit
    } finally {
        if ($null -eq $previous) { Remove-Item Env:COMPOSE_ENV_FILE -ErrorAction SilentlyContinue }
        else { $env:COMPOSE_ENV_FILE = $previous }
    }
}

function Invoke-RootScalar([string]$Project, [string]$EnvironmentFile, [string]$Sql) {
    $previous = $env:COMPOSE_ENV_FILE
    try {
        $env:COMPOSE_ENV_FILE = $EnvironmentFile.Replace('\', '/')
        $output = $Sql | & docker compose --env-file $EnvironmentFile -p $Project -f $compose exec -T mysql sh -c @'
set -eu
umask 077
cfg=$(mktemp)
trap 'rm -f $cfg' EXIT
printf '[client]\nuser=\047' > $cfg
printenv MYSQL_USER | sed -e 's/\\/\\\\/g' -e s/\'/\\\\\'/g | tr -d '\r\n' >> $cfg
printf '\047\npassword=\047' >> $cfg
printenv MYSQL_PASSWORD | sed -e 's/\\/\\\\/g' -e s/\'/\\\\\'/g | tr -d '\r\n' >> $cfg
printf '\047\n' >> $cfg
mysql --defaults-extra-file=$cfg -N -B $MYSQL_DATABASE
'@
        if ($LASTEXITCODE -ne 0) { throw "Root Compose SQL failed: $Project" }
        return [long](@($output)[-1])
    } finally {
        if ($null -eq $previous) { Remove-Item Env:COMPOSE_ENV_FILE -ErrorAction SilentlyContinue }
        else { $env:COMPOSE_ENV_FILE = $previous }
    }
}

function Invoke-RootComposeOutput([string]$Project, [string]$EnvironmentFile, [string[]]$Arguments) {
    $previous = $env:COMPOSE_ENV_FILE
    try {
        $env:COMPOSE_ENV_FILE = $EnvironmentFile.Replace('\', '/')
        $output = & docker compose --env-file $EnvironmentFile -p $Project -f $compose @Arguments
        if ($LASTEXITCODE -ne 0) { throw "Root Compose failed (exit=$LASTEXITCODE): $Arguments" }
        return ($output -join "`n").Trim()
    } finally {
        if ($null -eq $previous) { Remove-Item Env:COMPOSE_ENV_FILE -ErrorAction SilentlyContinue }
        else { $env:COMPOSE_ENV_FILE = $previous }
    }
}

function Invoke-RootTool([string]$Tool, [string]$Project, [string]$EnvironmentFile,
                         [hashtable]$Parameters) {
    $previous = $env:COMPOSE_ENV_FILE
    try {
        $env:COMPOSE_ENV_FILE = $EnvironmentFile.Replace('\', '/')
        return & $Tool @Parameters
    } finally {
        if ($null -eq $previous) { Remove-Item Env:COMPOSE_ENV_FILE -ErrorAction SilentlyContinue }
        else { $env:COMPOSE_ENV_FILE = $previous }
    }
}

New-Item -ItemType Directory -Path $tempRoot | Out-Null
Write-EnvironmentFile $sourceEnv 18122 19122 33307
Write-EnvironmentFile $restoreEnv 18123 19123 33308
$result = [ordered]@{status='FAIL'}
try {
    foreach ($project in @($sourceProject,$restoreProject)) {
        if (& docker ps -aq --filter "label=com.docker.compose.project=$project") {
            throw "Refusing to reuse root verification project: $project"
        }
    }

    Invoke-RootCompose $sourceProject $sourceEnv @('config','--quiet') | Out-Null
    Invoke-RootCompose $sourceProject $sourceEnv @('up','-d','--build','--wait','mysql','app') | Out-Null
    $liveness = Invoke-C12HttpRequest -Uri 'http://127.0.0.1:19122/actuator/health/liveness'
    $readiness = Invoke-C12HttpRequest -Uri 'http://127.0.0.1:19122/actuator/health/readiness'
    $unauthenticated = Invoke-C12HttpRequest -Uri 'http://127.0.0.1:19122/actuator/prometheus'
    if ($liveness.StatusCode -ne 200 -or $readiness.StatusCode -ne 200 -or
            ($unauthenticated.StatusCode -ne 401 -and $unauthenticated.StatusCode -ne 403)) {
        throw 'Root Compose management security/health smoke failed'
    }

    $body = @{username='c12root'; password='C12Root!2026'; fullName='C12 Root Unicode Đặng'; email='c12root@example.invalid'} |
        ConvertTo-Json -Compress
    $registered = Invoke-C12HttpRequest -Uri 'http://127.0.0.1:18122/api/v1/auth/register' -Method POST -Body $body
    if ($registered.StatusCode -lt 200 -or $registered.StatusCode -ge 300) { throw 'Root Compose registration failed' }
    $loginBody = @{username='c12root'; password='C12Root!2026'} | ConvertTo-Json -Compress
    $login = Invoke-C12HttpRequest -Uri 'http://127.0.0.1:18122/api/v1/auth/login' -Method POST -Body $loginBody
    $token = ($login.Content | ConvertFrom-Json).data.accessToken
    $metrics = Invoke-C12HttpRequest -Uri 'http://127.0.0.1:19122/actuator/prometheus' -Headers @{Authorization="Bearer $token"}
    if ($metrics.StatusCode -ne 200 -or $metrics.Content -notmatch 'digitalwallet_outbox_events') {
        throw 'Root Compose authenticated Prometheus failed'
    }

    $binding = Invoke-RootComposeOutput $sourceProject $sourceEnv @('port','app','9091')
    $address = Invoke-RootComposeOutput $sourceProject $sourceEnv @('exec','-T','app','printenv','MANAGEMENT_SERVER_ADDRESS')
    if ($address -ne '0.0.0.0' -or $binding -notmatch '^127\.0\.0\.1:' -or
            $binding -match '^(0\.0\.0\.0|\[::\]):') { throw "Unsafe root management binding: $address/$binding" }

    $beforeUsers = Invoke-RootScalar $sourceProject $sourceEnv 'SELECT COUNT(*) FROM users;'
    $beforeWallets = Invoke-RootScalar $sourceProject $sourceEnv 'SELECT COUNT(*) FROM wallets;'
    Invoke-RootCompose $sourceProject $sourceEnv @('stop','app') | Out-Null
    $watch = [Diagnostics.Stopwatch]::StartNew()
    $backupInfo = Invoke-RootTool $backupScript $sourceProject $sourceEnv @{
        ComposeFile=$compose; Project=$sourceProject; Service='mysql'; Database=$database
        OutputPath=$backup; EnvironmentFile=$sourceEnv
    }
    $watch.Stop()

    Invoke-RootCompose $restoreProject $restoreEnv @('up','-d','--wait','mysql') | Out-Null
    $restoreWatch = [Diagnostics.Stopwatch]::StartNew()
    Invoke-RootTool $restoreScript $restoreProject $restoreEnv @{
        ComposeFile=$compose; Project=$restoreProject; Service='mysql'; Database=$database
        BackupPath=$backup; ExpectedSha256=$backupInfo.Sha256; EnvironmentFile=$restoreEnv
    } | Out-Null
    Invoke-RootCompose $restoreProject $restoreEnv @('up','-d','--wait','app') | Out-Null
    $restoreWatch.Stop()
    $restoredLive = Invoke-C12HttpRequest -Uri 'http://127.0.0.1:19123/actuator/health/liveness'
    $restoredReady = Invoke-C12HttpRequest -Uri 'http://127.0.0.1:19123/actuator/health/readiness'
    $afterUsers = Invoke-RootScalar $restoreProject $restoreEnv 'SELECT COUNT(*) FROM users;'
    $afterWallets = Invoke-RootScalar $restoreProject $restoreEnv 'SELECT COUNT(*) FROM wallets;'
    if ($restoredLive.StatusCode -ne 200 -or $restoredReady.StatusCode -ne 200 -or
            $beforeUsers -ne $afterUsers -or $beforeWallets -ne $afterWallets) {
        throw 'Root Compose restore preservation/startup failed'
    }

    $result = [ordered]@{
        status='PASS'; services='mysql,app'; containerManagementAddress=$address; hostManagementBinding=$binding
        livenessStatus=$liveness.StatusCode; readinessStatus=$readiness.StatusCode
        unauthenticatedPrometheusStatus=$unauthenticated.StatusCode; authenticatedPrometheusStatus=$metrics.StatusCode
        backupBytes=$backupInfo.Bytes; backupSha256=$backupInfo.Sha256
        backupDurationMilliseconds=$watch.ElapsedMilliseconds
        restoreAndStartupDurationMilliseconds=$restoreWatch.ElapsedMilliseconds
        usersBefore=$beforeUsers; usersAfter=$afterUsers; walletsBefore=$beforeWallets; walletsAfter=$afterWallets
    }
} finally {
    Invoke-RootCompose $sourceProject $sourceEnv @('down','--volumes','--remove-orphans') -AllowFailure | Out-Null
    Invoke-RootCompose $restoreProject $restoreEnv @('down','--volumes','--remove-orphans') -AllowFailure | Out-Null
    Remove-Item -LiteralPath $tempRoot -Recurse -Force -ErrorAction SilentlyContinue
}

$result | ConvertTo-Json -Compress
