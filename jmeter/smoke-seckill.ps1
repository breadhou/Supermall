param(
    [Parameter(Mandatory)][string]$RunId,
    [string]$BaseUrl = 'http://localhost:18083',
    [string]$JMeter = 'D:\tools\apache-jmeter-5.6.3\bin\jmeter.bat',
    [ValidateRange(1, 100)][int]$UserCount = 10,
    [ValidateRange(1, 1000000)][int]$InitialStock = 100
)
$ErrorActionPreference = 'Stop'
if ($RunId -notmatch '^[A-Za-z0-9_-]{1,64}$' -or $UserCount -lt 1 -or $UserCount -gt 100) { throw 'Invalid run parameters' }
foreach ($name in @('LOADTEST_PASSWORD','LOADTEST_ADMIN_USERNAME','LOADTEST_ADMIN_PASSWORD')) {
    if (-not [Environment]::GetEnvironmentVariable($name)) { throw "Missing environment variable $name" }
}
$root = Split-Path -Parent $PSScriptRoot
Set-Location $root
$run = Join-Path $root "jmeter/runs/$RunId"
if (Test-Path -LiteralPath $run) { throw 'Run directory already exists' }
New-Item -ItemType Directory -Path $run | Out-Null
& python 'scripts/seckill_throughput.py' prepare --run-directory $run --run-id $RunId --initial-stock $InitialStock
if ($LASTEXITCODE -ne 0) { throw 'Fixture preparation failed' }
$fixture = Get-Content -Raw -LiteralPath (Join-Path $run 'fixture.json') | ConvertFrom-Json
& "$PSScriptRoot/prepare-users.ps1" -BaseUrl $BaseUrl -UserCount $UserCount -Password $env:LOADTEST_PASSWORD -OutputFile (Join-Path $run 'users.csv') -UsernamePrefix $RunId
& "$PSScriptRoot/prepare-token-paths.ps1" -BaseUrl $BaseUrl -UsersFile (Join-Path $run 'users.csv') -ItemId $fixture.itemId -Count $UserCount -OutputFile (Join-Path $run 'token-paths.csv')
& "$PSScriptRoot/prepare-admin-token.ps1" -BaseUrl $BaseUrl -Username $env:LOADTEST_ADMIN_USERNAME -Password $env:LOADTEST_ADMIN_PASSWORD -OutputFile (Join-Path $run 'admin-token.csv')
Copy-Item -LiteralPath (Join-Path $run 'token-paths.csv') -Destination (Join-Path $run 'all-token-paths.csv')
$plan = @{schemaVersion=2; itemId=$fixture.itemId; totalDurationSeconds=60; drainDurationSeconds=15; usersRequired=$UserCount; totalSamples=$UserCount; baseUrl=$BaseUrl; steps=@(@{stage='step-1'; startOffsetSeconds=0; durationSeconds=60})}
$plan | ConvertTo-Json -Depth 5 | Set-Content -LiteralPath (Join-Path $run 'plan.json') -Encoding utf8
$uri = [Uri]$BaseUrl
$nativeArgs = @('-n','-t','jmeter/seckill-execute-qps.jmx','-l',(Join-Path $run 'raw.jtl'),'-j',(Join-Path $run 'jmeter.log'),"-Jhost=$($uri.Host)","-Jport=$($uri.Port)","-JitemId=$($fixture.itemId)","-Jthreads=$UserCount",'-JrampUp=1','-Jduration=60',"-JtokenPathFile=$(Join-Path $run 'token-paths.csv')","-JadminTokenFile=$(Join-Path $run 'admin-token.csv')",'-Jjmeter.save.saveservice.output_format=xml','-Jjmeter.save.saveservice.response_data=true','-Jjmeter.save.saveservice.url=true')
& $JMeter @nativeArgs
if ($LASTEXITCODE -ne 0) { throw 'JMeter failed' }
& python 'scripts/seckill_jtl_summary.py' (Join-Path $run 'raw.jtl') --oracle-output (Join-Path $run 'results.jtl')
if ($LASTEXITCODE -ne 0) { throw 'JTL conversion failed' }
Start-Sleep -Seconds 15
& python 'scripts/seckill_throughput.py' verify --run-directory $run
if ($LASTEXITCODE -ne 0) { throw 'Consistency verification failed; inspect consistency.json' }
