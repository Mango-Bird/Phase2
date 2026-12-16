param(
    [Parameter(Mandatory = $true)][string]$ComposeFile,
    [Parameter(Mandatory = $true)][string]$Project,
    [Parameter(Mandatory = $true)][string]$BackupPath,
    [Parameter(Mandatory = $true)][string]$ExpectedSha256,
    [string]$Service = 'mysql',
    [string]$Database = '',
    [string]$EnvironmentFile = ''
)

$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
. (Join-Path $PSScriptRoot 'VerificationSupport.ps1')

$compose = [IO.Path]::GetFullPath($ComposeFile)
$backup = [IO.Path]::GetFullPath($BackupPath)
$verified = Assert-C12BackupFile $backup $ExpectedSha256
$environmentArgs = @()
if ($EnvironmentFile) {
    $environment = [IO.Path]::GetFullPath($EnvironmentFile)
    if (-not (Test-Path -LiteralPath $environment -PathType Leaf)) { throw "Environment file not found: $environment" }
    $environmentArgs = @('--env-file', $environment)
}
$containerPath = "/tmp/c12-restore-$([guid]::NewGuid().ToString('N')).sql"
$containerId = (& docker compose @environmentArgs -p $Project -f $compose ps -q $Service).Trim()
if ($LASTEXITCODE -ne 0 -or [string]::IsNullOrWhiteSpace($containerId)) {
    throw "Cannot resolve running Compose service: $Project/$Service"
}

$databaseArgs = @()
if ($Database) { $databaseArgs = @('-e', "C12_TARGET_DATABASE=$Database") }
try {
    & docker cp $backup "${containerId}:$containerPath" | Out-Null
    if ($LASTEXITCODE -ne 0) { throw "docker cp failed for $Project/$Service restore" }
    & docker compose @environmentArgs -p $Project -f $compose exec -T -e "C12_RESTORE_PATH=$containerPath" @databaseArgs $Service sh -c @'
set -eu
umask 077
cfg=$(mktemp)
trap 'rm -f $cfg' EXIT
printf '[client]\nuser=\047' > $cfg
printenv MYSQL_USER | sed -e 's/\\/\\\\/g' -e s/\'/\\\\\'/g | tr -d '\r\n' >> $cfg
printf '\047\npassword=\047' >> $cfg
printenv MYSQL_PASSWORD | sed -e 's/\\/\\\\/g' -e s/\'/\\\\\'/g | tr -d '\r\n' >> $cfg
printf '\047\n' >> $cfg
db=${C12_TARGET_DATABASE:-$MYSQL_DATABASE}
test -n "$db"
mysql --defaults-extra-file=$cfg $db < $C12_RESTORE_PATH
'@
    if ($LASTEXITCODE -ne 0) { throw "Restore import failed for $Project/$Service" }
    return $verified
} finally {
    & docker compose @environmentArgs -p $Project -f $compose exec -T -e "C12_RESTORE_PATH=$containerPath" $Service sh -c 'rm -f "$C12_RESTORE_PATH"' 2>$null | Out-Null
}
