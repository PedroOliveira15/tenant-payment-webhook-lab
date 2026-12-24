#Requires -Version 7.4
Set-StrictMode -Version 3.0
$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true

$java = 'java'
if ($env:JAVA_HOME) {
    $binary = $IsWindows ? 'java.exe' : 'java'
    $java = Join-Path $env:JAVA_HOME "bin/$binary"
}

function Wait-ApiPort([Diagnostics.Process]$Process) {
    $timer = [Diagnostics.Stopwatch]::StartNew()
    while (!$Process.HasExited -and $timer.Elapsed.TotalSeconds -lt 45) {
        if (Test-Path -LiteralPath target/api.log) {
            $match = Select-String -LiteralPath target/api.log -Pattern 'Tomcat started on port (\d+)' |
                Select-Object -First 1
            if ($match) { return [int]$match.Matches[0].Groups[1].Value }
        }
        Start-Sleep -Milliseconds 200
    }
    throw 'API failed to start. Check target/api.log and target/api.err.log.'
}

function New-LabSecret {
    [Convert]::ToHexString([Security.Cryptography.RandomNumberGenerator]::GetBytes(32))
}

# The database is disposable. Never reuse a running Compose project or its volume.
function Start-LabDatabase([string]$Password) {
    $image = (Get-Content -LiteralPath src/test/resources/postgres-image.txt -Raw).Trim()
    if ($image -cnotmatch '^postgres@sha256:[a-f0-9]{64}$') { throw 'Expected a pinned PostgreSQL image.' }
    $previous = $env:POSTGRES_PASSWORD
    try {
        $env:POSTGRES_PASSWORD = $Password
        docker run --detach --rm --publish 127.0.0.1::5432 --env POSTGRES_PASSWORD `
            --label lab.check=tenant-payment-webhook-lab --health-interval=1s --health-timeout=3s `
            --health-retries=30 --health-cmd 'pg_isready -h 127.0.0.1 -U postgres' $image
    } finally {
        $env:POSTGRES_PASSWORD = $previous
    }
}

function Wait-DatabasePort([string]$Id) {
    $timer = [Diagnostics.Stopwatch]::StartNew()
    while ($timer.Elapsed.TotalSeconds -lt 45) {
        $status = docker inspect --format '{{.State.Health.Status}}' $Id
        if ($status -eq 'healthy') {
            $endpoint = docker port $Id 5432/tcp
            if ($endpoint -notmatch '^127\.0\.0\.1:(\d+)$') { throw 'Database must bind to loopback.' }
            return [int]$Matches[1]
        }
        if ($status -eq 'unhealthy') { break }
        Start-Sleep -Milliseconds 400
    }
    throw 'PostgreSQL failed its readiness check.'
}

$jars = @(Get-ChildItem -LiteralPath target -File -Filter 'tenant-payment-webhook-lab-*.jar')
if ($jars.Count -ne 1) { throw 'Expected one packaged API. Run mvn clean verify first.' }
$server = $null
$password = New-LabSecret
$database = Start-LabDatabase $password
if ($database -cnotmatch '^[0-9a-f]{64}$') { throw 'Unexpected database container ID.' }

try {
    $dbPort = Wait-DatabasePort $database
    $settings = @{
        SPRING_DATASOURCE_URL = "jdbc:postgresql://127.0.0.1:$dbPort/postgres"
        SPRING_DATASOURCE_USERNAME = 'postgres'
        SPRING_DATASOURCE_PASSWORD = $password
        SPRING_FLYWAY_URL = $null
        SPRING_APPLICATION_JSON = $null
        ALPHA_WEBHOOK_SECRET = New-LabSecret
        BETA_WEBHOOK_SECRET = New-LabSecret
    }
    $options = @{
        FilePath = $java
        ArgumentList = @(
            '-jar', "target/$($jars[0].Name)", '--server.address=127.0.0.1', '--server.port=0',
            '--spring.profiles.active=demo'
        )
        Environment = $settings
        RedirectStandardOutput = 'target/api.log'
        RedirectStandardError = 'target/api.err.log'
        PassThru = $true
    }
    if ($IsWindows) { $options.WindowStyle = 'Hidden' }
    $server = Start-Process @options
    $port = Wait-ApiPort $server
    $origin = "http://127.0.0.1:$port"

    $keys = @{ alpha = $settings.ALPHA_WEBHOOK_SECRET; beta = $settings.BETA_WEBHOOK_SECRET }
    $results = @( & ./scripts/demo.ps1 -BaseUrl $origin -Secrets $keys )
    $outcomes = @($results | ForEach-Object { "$($_.Tenant)=$($_.Outcome)" }) -join ','
    if ($outcomes -cne 'alpha=APPLIED,alpha=DUPLICATE_EVENT,beta=APPLIED,alpha=ALREADY_PAID') {
        throw "Unexpected tenant or webhook outcome: $outcomes"
    }
    Write-Host "PASS | $outcomes"

    # Check each tenant separately so an extra activation cannot hide a missing one.
    $query = @'
SELECT p.tenant_id, p.state,
       (SELECT count(*) FROM receipt r WHERE (r.tenant_id, r.payment_id) = (p.tenant_id, p.payment_id)),
       (SELECT count(*) FROM benefit_access b WHERE (b.tenant_id, b.payment_id) = (p.tenant_id, p.payment_id))
FROM payment p ORDER BY p.tenant_id;
'@
    $rows = docker exec $database psql -X -U postgres -At -v ON_ERROR_STOP=1 -c $query
    if (($rows -join ',') -cne 'alpha|PAID|2|1,beta|PAID|1|1') {
        throw 'Expected two paid payments, three receipts and one activation per tenant.'
    }
    Write-Host 'PASS | PostgreSQL | 3 receipts, 1 activation per tenant'
} finally {
    try {
        if ($server) {
            if (!$server.HasExited) {
                $server.Kill($true)
                $server.WaitForExit()
            }
            $server.Dispose()
        }
    } finally {
        # Only stop this run's container. Docker removes it and its anonymous volume.
        docker stop --timeout 5 $database | Out-Null
    }
}
