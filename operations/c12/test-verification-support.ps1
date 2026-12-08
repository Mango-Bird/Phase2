param([string]$RepositoryRoot = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path)

$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
. (Join-Path $PSScriptRoot 'VerificationSupport.ps1')

$passed = 0
function Assert-True([bool]$Condition, [string]$Message) {
    if (-not $Condition) { throw $Message }
    $script:passed++
}
function Assert-Throws([scriptblock]$Action, [string]$Message) {
    try { & $Action; throw $Message } catch {
        if ($_.Exception.Message -eq $Message) { throw }
        $script:passed++
    }
}

$expected = 'digitalwallet-docs/phase2/evidence/c12-b-test.json'
$cases = @(
    'digitalwallet-docs\phase2\evidence\c12-b-test.json',
    'digitalwallet-docs/phase2/evidence/c12-b-test.json',
    'digitalwallet-docs\phase2/evidence\c12-b-test.json',
    (Join-Path $RepositoryRoot 'digitalwallet-docs\phase2\evidence\c12-b-test.json')
)
foreach ($case in $cases) {
    $resolved = Resolve-C12EvidencePath $RepositoryRoot $case
    Assert-True ($resolved.RepositoryRelativePath -eq $expected) "Path normalization failed: $case"
}
Assert-Throws { Resolve-C12EvidencePath $RepositoryRoot '..\outside.json' | Out-Null } 'Outside path was accepted'
Assert-Throws { Resolve-C12EvidencePath $RepositoryRoot 'digitalwallet-docs\phase2\contracts\bad.json' | Out-Null } 'Wrong scope was accepted'
$cleanCases = @(
    '?? digitalwallet-docs\phase2\evidence\c12-b-test.json',
    '?? digitalwallet-docs/phase2/evidence/c12-b-test.json',
    '?? digitalwallet-docs\phase2/evidence\c12-b-test.json'
)
foreach ($cleanCase in $cleanCases) {
    Assert-True (@(Get-C12UnexpectedStatusEntries @($cleanCase) $expected).Count -eq 0) `
        "Clean-tree gate rejected valid evidence path: $cleanCase"
}
Assert-True (@(Get-C12UnexpectedStatusEntries @(' M README.md') $expected).Count -eq 1) `
    'Clean-tree gate accepted an unrelated change'

$hex = New-C12SecureHex 24
Assert-True ($hex -match '^[0-9a-f]{48}$') 'Secure hex format changed'

$port = Get-Random -Minimum 22000 -Maximum 45000
$server = Start-Job -ScriptBlock {
    param($Port)
    $listener = New-Object Net.Sockets.TcpListener([Net.IPAddress]::Loopback, $Port)
    $listener.Start()
    try {
        foreach ($index in 1..2) {
            $client = $listener.AcceptTcpClient()
            try {
                $stream = $client.GetStream()
                $reader = New-Object IO.StreamReader($stream, [Text.Encoding]::ASCII, $false, 1024, $true)
                $requestLine = $reader.ReadLine()
                while ($reader.ReadLine()) {}
                if ($requestLine -match ' /ok ') { $status='200 OK'; $body='success' }
                else { $status='409 Conflict'; $body='expected conflict' }
                $bodyBytes = [Text.Encoding]::UTF8.GetBytes($body)
                $head = "HTTP/1.1 $status`r`nContent-Type: text/plain; charset=utf-8`r`nContent-Length: $($bodyBytes.Length)`r`nConnection: close`r`n`r`n"
                $headBytes = [Text.Encoding]::ASCII.GetBytes($head)
                $stream.Write($headBytes, 0, $headBytes.Length)
                $stream.Write($bodyBytes, 0, $bodyBytes.Length)
                $stream.Flush()
            } finally { $client.Dispose() }
        }
    } finally { $listener.Stop() }
} -ArgumentList $port
try {
    Start-Sleep -Milliseconds 700
    $ok = Invoke-C12HttpRequest -Uri "http://127.0.0.1:$port/ok"
    Assert-True ($ok.StatusCode -eq 200 -and $ok.Content -eq 'success') 'HTTP success handling failed'
    $expectedError = Invoke-C12HttpRequest -Uri "http://127.0.0.1:$port/expected"
    Assert-True ($expectedError.StatusCode -eq 409 -and $expectedError.Content -eq 'expected conflict') 'Expected HTTP error handling failed'
    Wait-Job $server -Timeout 10 | Out-Null
    Assert-Throws { Invoke-C12HttpRequest -Uri "http://127.0.0.1:$port/unreachable" -TimeoutSec 1 | Out-Null } 'Network failure was swallowed'
} finally {
    Stop-Job $server -ErrorAction SilentlyContinue
    Remove-Job $server -Force -ErrorAction SilentlyContinue
}

$temp = Join-Path ([IO.Path]::GetTempPath()) "c12-support-$([guid]::NewGuid().ToString('N'))"
New-Item -ItemType Directory -Path $temp | Out-Null
try {
    $empty = Join-Path $temp 'empty.sql'
    [IO.File]::WriteAllBytes($empty, (New-Object byte[] 0))
    Assert-Throws { Assert-C12BackupFile $empty | Out-Null } 'Empty backup was accepted'
    $bom = Join-Path $temp 'utf16.sql'
    [IO.File]::WriteAllBytes($bom, [byte[]](0xFF,0xFE,0x41,0x00))
    Assert-Throws { Assert-C12BackupFile $bom | Out-Null } 'UTF-16 backup was accepted'
    $valid = Join-Path $temp 'valid.sql'
    [IO.File]::WriteAllBytes($valid, [Text.Encoding]::UTF8.GetBytes('-- valid dump'))
    $file = Assert-C12BackupFile $valid
    Assert-True ($file.Bytes -gt 0 -and $file.Utf16Bom -eq $false) 'Valid backup validation failed'
    Assert-Throws { Assert-C12BackupFile $valid ('0' * 64) | Out-Null } 'Checksum mismatch was accepted'
} finally {
    Remove-Item -LiteralPath $temp -Recurse -Force -ErrorAction SilentlyContinue
}

[pscustomobject]@{
    status = 'PASS'
    assertions = $passed
    psVersion = $PSVersionTable.PSVersion.ToString()
    psEdition = $PSVersionTable.PSEdition
    clrVersion = if ($PSVersionTable.ContainsKey('CLRVersion')) { $PSVersionTable.CLRVersion.ToString() } else { [Environment]::Version.ToString() }
} | ConvertTo-Json -Compress
