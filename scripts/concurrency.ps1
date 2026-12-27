#Requires -Version 7.4
param(
    [switch]$Benchmark,
    [string]$Python = ($IsWindows ? 'python' : 'python3')
)
Set-StrictMode -Version 3.0
$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true

# Never connect a local test runner to a remote database or Docker daemon.
function Get-LocalSocket {
    $local = '\A(?:unix:///(?!/)[^\r\n]+|npipe:////\./pipe/[\w.-]+)\z'
    if ($env:DOCKER_HOST -and $env:DOCKER_HOST -cnotmatch $local) { throw 'Use a local Docker socket.' }
    $context = docker context show
    $endpoint = docker context inspect $context --format '{{.Endpoints.docker.Host}}'
    if ($endpoint -isnot [string] -or $endpoint -cnotmatch $local) { throw 'Local Docker only.' }
    return $endpoint
}

function Build-Reader([string]$Commit, [ValidateSet('A','B')][string]$Name) {
    if ($Commit -cnotmatch '^[a-f0-9]{40}$' -or (git rev-parse --verify "$Commit^{commit}") -cne $Commit) {
        throw 'Use a full Git clone containing both releases.'
    }
    $source = Join-Path $session $Name
    git -c core.autocrlf=false archive --format=zip "--output=$source.zip" $Commit -- pom.xml src/main
    Expand-Archive -LiteralPath "$source.zip" -DestinationPath $source
    if ($Name -eq 'B') {
        # Compile the probes as test classes only. Do not add them to a Spring Boot JAR.
        $test = Join-Path $source 'src/test/java/br/dev/pedro/lab'
        [void][IO.Directory]::CreateDirectory($test)
        foreach ($file in 'LabClient','LocalPair','Compatibility','Workload','BenchmarkData','Experiment') {
            Copy-Item -LiteralPath "src/test/java/br/dev/pedro/lab/$file.java" -Destination $test
        }
    }
    mvn -B -ntp -C -f "$source/pom.xml" -DskipTests package
    $jars = @(Get-ChildItem -LiteralPath "$source/target" -Filter '*.jar' -File)
    if ($jars.Count -ne 1) { throw "Expected one application JAR for $Name." }
    Copy-Item -LiteralPath $jars[0].FullName -Destination "$work/$Name.jar"
}

function Start-ProbeDatabase {
    $image = (Get-Content -Raw -LiteralPath 'src/test/resources/postgres-image.txt').Trim()
    if ($image -cnotmatch '^postgres@sha256:[a-f0-9]{64}$') { throw 'Missing PostgreSQL digest.' }
    $settings = @('--rm','-d','--name',$label,'--label',"tenant.lab=$label",
        '--publish','127.0.0.1::5432','--tmpfs','/var/lib/postgresql/data',
        '-e','POSTGRES_USER=payments_lab','-e',"POSTGRES_DB=$label",'-e','POSTGRES_PASSWORD')
    $previous = $env:POSTGRES_PASSWORD
    try {
        $env:POSTGRES_PASSWORD = $password
        $id = docker --host $socket run @settings $image
        if ($id -isnot [string] -or $id -cnotmatch '^[0-9a-f]{64}$') { throw 'Unrecognized container.' }
        return $id
    } finally {
        $env:POSTGRES_PASSWORD = $previous
    }
}

function Wait-ProbeDatabase([string]$Id) {
    $mapped = docker --host $socket port $Id 5432/tcp
    if ($mapped -isnot [string] -or $mapped -cnotmatch '\A127\.0\.0\.1:(\d+)\z') { throw 'Expected a loopback port.' }
    $port = $Matches[1]
    for ($i = 0; $i -lt 90; $i++) {
        # The first initialization server listens only on a Unix socket.
        $PSNativeCommandUseErrorActionPreference = $false
        docker --host $socket exec $Id pg_isready -q -h 127.0.0.1 -U payments_lab -d $label
        $ready = $LASTEXITCODE
        $PSNativeCommandUseErrorActionPreference = $true
        if ($ready -eq 0) { return $port }
        Start-Sleep -Milliseconds 250
    }
    throw 'Local PostgreSQL did not start.'
}

function Invoke-Experiment {
    $id = Start-ProbeDatabase
    $oldPassword = $env:LAB_PASSWORD
    $oldDatabase = $env:LAB_DATABASE
    $oldPort = $env:LAB_DB_PORT
    try {
        $env:LAB_DB_PORT = Wait-ProbeDatabase $id
        $env:LAB_PASSWORD = $password
        $env:LAB_DATABASE = $label
        Push-Location -LiteralPath $session
        try {
            $mode = $Benchmark ? 'benchmark' : 'rollout'
            $options = @('-Dloader.path=B/target/test-classes','-Dloader.main=br.dev.pedro.lab.Experiment',
                '-cp','target/comparison/B.jar','org.springframework.boot.loader.launch.PropertiesLauncher',$mode)
            java @options
        } finally {
            Pop-Location
        }
    } finally {
        $env:LAB_PASSWORD = $oldPassword
        $env:LAB_DATABASE = $oldDatabase
        $env:LAB_DB_PORT = $oldPort
        $who = docker --host $socket inspect --type container --format '{{.Id}} {{.Name}} {{index .Config.Labels "tenant.lab"}}' $id
        if ($who -cne "$id /$label $label") { throw 'Refusing to stop an unexpected container.' }
        docker --host $socket stop --timeout 8 $id | Out-Null
    }
}

Push-Location -LiteralPath (Split-Path -Parent $PSScriptRoot)
try {
    $socket = Get-LocalSocket
    $label = 'bench_' + [guid]::NewGuid().ToString('N')
    $session = Join-Path (Get-Location).Path "target/$label"
    $work = Join-Path $session 'target/comparison'
    New-Item -ItemType Directory -Path $work | Out-Null
    $password = [Convert]::ToHexString([Security.Cryptography.RandomNumberGenerator]::GetBytes(32))
    $baseline = 'c910e7483ee5225b98e6c6f2b2f36b8430e8ed79'
    # Compare frozen production sources for the paper. Smoke-test the checked-out commit on every PR.
    $candidate = $Benchmark ? '7d81d40cb533a04c43a07f8cd0951331eea7c5f1' : (git rev-parse HEAD)
    Write-Host "Versions | A $baseline | B $candidate"
    Build-Reader $baseline 'A'
    Build-Reader $candidate 'B'
    Invoke-Experiment
    if ($Benchmark) {
        & $Python -B scripts/check_benchmark.py "$work/candidate.json" --summary "$session/summary.json"
        Move-Item -LiteralPath "$work/candidate.json" -Destination "$session/results.json"
        & $Python -B scripts/plot_benchmark.py "$session/results.json" --output "$session/latency.svg"
        Write-Host "Verified results | target/$label"
    }
} finally {
    Pop-Location
}
