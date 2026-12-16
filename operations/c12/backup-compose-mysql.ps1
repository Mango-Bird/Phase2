param(
    [Parameter(Mandatory = $true)][string]$ComposeFile,
    [Parameter(Mandatory = $true)][string]$Project,
    [Parameter(Mandatory = $true)][string]$OutputPath,
    [string]$Service = 'mysql',
    [string]$Database = '',
    [string]$EnvironmentFile = ''
)

$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
. (Join-Path $PSScriptRoot 'VerificationSupport.ps1')

$compose = [IO.Path]::GetFullPath($ComposeFile)
$output = [IO.Path]::GetFullPath($OutputPath)
$parent = Split-Path -Parent $output
if (-not (Test-Path -LiteralPath $compose -PathType Leaf)) { throw "Compose file not found: $compose" }
if (-not (Test-Path -LiteralPath $parent -PathType Container)) { throw "Backup directory not found: $parent" }
if (Test-Path -LiteralPath $output) { throw "Refusing to overwrite existing backup: $output" }
$environmentArgs = @()
if ($EnvironmentFile) {
    $environment = [IO.Path]::GetFullPath($EnvironmentFile)
    if (-not (Test-Path -LiteralPath $environment -PathType Leaf)) { throw "Environment file not found: $environment" }
    $environmentArgs = @('--env-file', $environment)
}

$candidate = "$output.partial-$([guid]::NewGuid().ToString('N'))"
$containerPath = "/tmp/c12-backup-$([guid]::NewGuid().ToString('N')).sql"
$containerId = (& docker compose @environmentArgs -p $Project -f $compose ps -q $Service).Trim()
if ($LASTEXITCODE -ne 0 -or [string]::IsNullOrWhiteSpace($containerId)) {
    throw "Cannot resolve running Compose service: $Project/$Service"
}

$databaseArgs = @()
if ($Database) { $databaseArgs = @('-e', "C12_TARGET_DATABASE=$Database") }
try {
    & docker compose @environmentArgs -p $Project -f $compose exec -T -e "C12_DUMP_PATH=$containerPath" @databaseArgs $Service sh -c @'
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
mysqldump --defaults-extra-file=$cfg --single-transaction --routines --triggers --events --hex-blob --no-tablespaces --result-file=$C12_DUMP_PATH $db
'@
    if ($LASTEXITCODE -ne 0) { throw "mysqldump failed for $Project/$Service" }

    & docker cp "${containerId}:$containerPath" $candidate | Out-Null
    if ($LASTEXITCODE -ne 0) { throw "docker cp failed for $Project/$Service backup" }
    $verified = Assert-C12BackupFile $candidate
    Move-Item -LiteralPath $candidate -Destination $output
    return [pscustomobject]@{Path=$output; Bytes=$verified.Bytes; Sha256=$verified.Sha256; Utf16Bom=$false}
} finally {
    & docker compose @environmentArgs -p $Project -f $compose exec -T -e "C12_DUMP_PATH=$containerPath" $Service sh -c 'rm -f "$C12_DUMP_PATH"' 2>$null | Out-Null
    if (Test-Path -LiteralPath $candidate) { Remove-Item -LiteralPath $candidate -Force }
}
