param(
    [string]$GatewayUrl = 'http://127.0.0.1:8088',
    [int]$BurstRequests = 20
)

$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
. (Join-Path (Join-Path $PSScriptRoot '..\c12') 'VerificationSupport.ps1')

$base = $GatewayUrl.TrimEnd('/')

# 1. Gateway health check
$health = Invoke-C12HttpRequest -Uri "$base/nginx-health" -TimeoutSec 5
if ($health.StatusCode -ne 200) {
    throw "Gateway health check failed: HTTP $($health.StatusCode)"
}

# 2. Gatekeeper check: /actuator must be blocked with 403
$actuator = Invoke-C12HttpRequest -Uri "$base/actuator/health" -TimeoutSec 5
if ($actuator.StatusCode -ne 403) {
    throw "Gatekeeper check failed: expected 403 for /actuator/health, got $($actuator.StatusCode)"
}

# 3. Throttling check: burst on /api/v1/auth/login must trigger 429
$counts = @{}
$body = '{"username":"throttle_probe","password":"invalid"}'
for ($i = 1; $i -le $BurstRequests; $i++) {
    $res = Invoke-C12HttpRequest -Method POST -Uri "$base/api/v1/auth/login" -Body $body -TimeoutSec 5
    $code = [string]$res.StatusCode
    if (-not $counts.ContainsKey($code)) { $counts[$code] = 0 }
    $counts[$code]++
}

$throttled = if ($counts.ContainsKey('429')) { $counts['429'] } else { 0 }
if ($throttled -lt 1) {
    throw "Throttling check failed: expected at least one HTTP 429 in $BurstRequests requests; observed=$($counts | ConvertTo-Json -Compress)"
}

[pscustomobject]@{
    status = 'PASS'
    gatewayUrl = $base
    healthStatus = $health.StatusCode
    actuatorStatus = $actuator.StatusCode
    burstRequests = $BurstRequests
    throttled429Count = $throttled
    statusCounts = $counts
} | ConvertTo-Json -Compress
