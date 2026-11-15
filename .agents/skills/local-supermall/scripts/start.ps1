[CmdletBinding()]
param(
    [ValidateRange(1, 65535)][int]$Port = 8080,
    [string]$Profile,
    [switch]$UseExistingJar,
    [string[]]$ApplicationArguments = @()
)

$ErrorActionPreference = 'Stop'
$repository = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '../../../..')).Path
$localEnvironment = Join-Path $repository '.env'
$required = @('MERCHANT_JWT_SECRET', 'MALL_WORKER_ID', 'MALL_DATACENTER_ID')
$configuration = '^(MERCHANT_JWT_SECRET|MALL_(WORKER|DATACENTER)_ID|SPRING_(DATASOURCE|DATA_REDIS|RABBITMQ)_[A-Z_]+)$'

if (Test-Path -LiteralPath $localEnvironment) {
    foreach ($line in Get-Content -LiteralPath $localEnvironment) {
        if ($line -notmatch '^\s*(?:export\s+)?([A-Z_][A-Z0-9_]*)\s*=\s*(.*?)\s*$') { continue }
        $name, $value = $Matches[1], $Matches[2]
        if ($name -notmatch $configuration -or (Test-Path -LiteralPath "Env:$name")) { continue }
        if ($value -match '^"(.*)"$' -or $value -match "^'(.*)'$") { $value = $Matches[1] }
        Set-Item -LiteralPath "Env:$name" -Value $value
    }
}

foreach ($name in $required) {
    if ([string]::IsNullOrWhiteSpace([Environment]::GetEnvironmentVariable($name))) {
        throw "Set $name in the environment or the repository's local .env."
    }
}

if ((Get-Service -Name MySQL80).Status -ne 'Running') {
    throw 'Start MySQL80 in an elevated PowerShell, then retry.'
}

$jar = Join-Path $repository 'mall-server/target/mall-server-1.0.0.jar'
$keepAlive = $null
Push-Location -LiteralPath $repository
try {
    if (-not $UseExistingJar) {
        $maven = (Get-Command mvn.cmd -ErrorAction SilentlyContinue).Source
        if (-not $maven) {
            $maven = 'D:/JetBrains/IntelliJ IDEA 2026.2/plugins/maven-plugin/lib/maven3/bin/mvn.cmd'
        }
        $mavenArguments = @('package', '-DskipTests')
        & $maven @mavenArguments
        if ($LASTEXITCODE -ne 0) { throw "Maven package exited with code $LASTEXITCODE." }
    }
    if (-not (Test-Path -LiteralPath $jar)) { throw "Build the server JAR at $jar first." }

    $wsl = (Get-Command wsl.exe).Source
    & $wsl -d Ubuntu -- docker start redis rabbitmq
    if ($LASTEXITCODE -ne 0) { throw "Starting the WSL containers exited with code $LASTEXITCODE." }
    $keepAlive = Start-Process -FilePath $wsl -ArgumentList @('-d', 'Ubuntu', '--', 'sleep', 'infinity') -WindowStyle Hidden -PassThru

    $javaArguments = @('-jar', $jar, "--server.port=$Port")
    if ($Profile) { $javaArguments += "--spring.profiles.active=$Profile" }
    & java.exe @javaArguments @ApplicationArguments
    if ($LASTEXITCODE -ne 0) { throw "Supermall exited with code $LASTEXITCODE." }
} finally {
    if ($keepAlive -and -not $keepAlive.HasExited) {
        Stop-Process -Id $keepAlive.Id -ErrorAction SilentlyContinue
    }
    Pop-Location
}
