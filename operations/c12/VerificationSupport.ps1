Set-StrictMode -Version Latest

function New-C12SecureHex {
    param([Parameter(Mandatory = $true)][ValidateRange(1, 4096)][int]$ByteCount)

    $bytes = New-Object byte[] $ByteCount
    $generator = [Security.Cryptography.RandomNumberGenerator]::Create()
    try {
        $generator.GetBytes($bytes)
    } finally {
        $generator.Dispose()
    }
    return ([BitConverter]::ToString($bytes)).Replace('-', '').ToLowerInvariant()
}

function Resolve-C12EvidencePath {
    param(
        [Parameter(Mandatory = $true)][string]$RepositoryRoot,
        [Parameter(Mandatory = $true)][string]$EvidencePath
    )

    if ([string]::IsNullOrWhiteSpace($EvidencePath)) { throw 'EvidencePath must not be empty.' }
    $root = [IO.Path]::GetFullPath($RepositoryRoot).TrimEnd([char[]]@('\', '/'))
    $allowedRoot = [IO.Path]::GetFullPath((Join-Path $root 'digitalwallet-docs\phase2\evidence'))
    if ([IO.Path]::IsPathRooted($EvidencePath)) {
        $fullPath = [IO.Path]::GetFullPath($EvidencePath)
    } else {
        $fullPath = [IO.Path]::GetFullPath((Join-Path $root $EvidencePath))
    }

    $comparison = if ([IO.Path]::DirectorySeparatorChar -eq '\') {
        [StringComparison]::OrdinalIgnoreCase
    } else {
        [StringComparison]::Ordinal
    }
    $allowedPrefix = $allowedRoot.TrimEnd([char[]]@('\', '/')) + [IO.Path]::DirectorySeparatorChar
    if (-not $fullPath.Equals($allowedRoot, $comparison) -and
            -not $fullPath.StartsWith($allowedPrefix, $comparison)) {
        throw "EvidencePath must stay under digitalwallet-docs/phase2/evidence: $EvidencePath"
    }
    if ($fullPath.Equals($allowedRoot, $comparison)) { throw 'EvidencePath must name a file.' }

    $relative = $fullPath.Substring($root.Length).TrimStart([char[]]@('\', '/')).Replace('\', '/')
    return [pscustomobject]@{
        FullPath = $fullPath
        RepositoryRelativePath = $relative
    }
}

function Get-C12UnexpectedStatusEntries {
    param(
        [string[]]$StatusLines,
        [Parameter(Mandatory = $true)][string]$NormalizedEvidencePath
    )
    return @($StatusLines | Where-Object {
        if ([string]::IsNullOrWhiteSpace($_) -or $_.Length -lt 4) { return $true }
        $path = $_.Substring(3).Replace('\', '/')
        $path -ne $NormalizedEvidencePath
    })
}

function Invoke-C12HttpRequest {
    param(
        [Parameter(Mandatory = $true)][string]$Uri,
        [ValidateSet('GET', 'POST', 'PUT', 'PATCH', 'DELETE', 'HEAD')][string]$Method = 'GET',
        [hashtable]$Headers = @{},
        [AllowNull()][object]$Body = $null,
        [string]$ContentType = 'application/json',
        [ValidateRange(1, 3600)][int]$TimeoutSec = 30
    )

    $request = [Net.HttpWebRequest]::Create($Uri)
    $request.Method = $Method
    $request.Timeout = $TimeoutSec * 1000
    $request.ReadWriteTimeout = $TimeoutSec * 1000
    $request.AllowAutoRedirect = $true
    $request.UserAgent = 'Phase2-C12-Verification/1.0'
    foreach ($entry in $Headers.GetEnumerator()) {
        switch -Regex ($entry.Key) {
            '^(?i:Accept)$' { $request.Accept = [string]$entry.Value; break }
            '^(?i:Content-Type)$' { $request.ContentType = [string]$entry.Value; break }
            '^(?i:User-Agent)$' { $request.UserAgent = [string]$entry.Value; break }
            default { $request.Headers[$entry.Key] = [string]$entry.Value }
        }
    }

    if ($null -ne $Body) {
        $payload = [Text.Encoding]::UTF8.GetBytes([string]$Body)
        $request.ContentType = $ContentType
        $request.ContentLength = $payload.Length
        try {
            $requestStream = $request.GetRequestStream()
            try { $requestStream.Write($payload, 0, $payload.Length) } finally { $requestStream.Dispose() }
        } catch {
            throw "Network request failed before a response for $Method ${Uri}: $($_.Exception.Message)"
        }
    }

    $response = $null
    try {
        try {
            $response = [Net.HttpWebResponse]$request.GetResponse()
        } catch [Net.WebException] {
            if ($null -eq $_.Exception.Response) {
                throw "Network request failed before a response for $Method ${Uri}: $($_.Exception.Message)"
            }
            $response = [Net.HttpWebResponse]$_.Exception.Response
        }

        $content = ''
        $stream = $response.GetResponseStream()
        if ($null -ne $stream) {
            $encoding = [Text.Encoding]::UTF8
            if (-not [string]::IsNullOrWhiteSpace($response.CharacterSet)) {
                try { $encoding = [Text.Encoding]::GetEncoding($response.CharacterSet) } catch {}
            }
            $reader = New-Object IO.StreamReader($stream, $encoding)
            try { $content = $reader.ReadToEnd() } finally { $reader.Dispose() }
        }
        return [pscustomobject]@{
            StatusCode = [int]$response.StatusCode
            Content = $content
            Headers = $response.Headers
        }
    } finally {
        if ($null -ne $response) { $response.Dispose() }
    }
}

function Get-C12FileSha256 {
    param([Parameter(Mandatory = $true)][string]$Path)
    return (Get-FileHash -LiteralPath $Path -Algorithm SHA256).Hash.ToLowerInvariant()
}

function Assert-C12BackupFile {
    param(
        [Parameter(Mandatory = $true)][string]$Path,
        [string]$ExpectedSha256 = ''
    )

    if (-not (Test-Path -LiteralPath $Path -PathType Leaf)) { throw "Backup file does not exist: $Path" }
    $item = Get-Item -LiteralPath $Path
    if ($item.Length -le 0) { throw "Backup file is empty: $Path" }
    $stream = [IO.File]::OpenRead($item.FullName)
    try {
        $first = $stream.ReadByte()
        $second = $stream.ReadByte()
    } finally {
        $stream.Dispose()
    }
    if (($first -eq 0xFF -and $second -eq 0xFE) -or ($first -eq 0xFE -and $second -eq 0xFF)) {
        throw "Backup file has an unexpected UTF-16 BOM: $Path"
    }
    $sha256 = Get-C12FileSha256 $item.FullName
    if ($ExpectedSha256 -and $sha256 -ne $ExpectedSha256.ToLowerInvariant()) {
        throw "Backup SHA-256 mismatch: expected $ExpectedSha256, got $sha256"
    }
    return [pscustomobject]@{Path=$item.FullName; Bytes=[long]$item.Length; Sha256=$sha256; Utf16Bom=$false}
}
