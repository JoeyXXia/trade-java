#Requires -Version 7.0
param([ValidateSet('migrate','validate','info')][string]$Action = 'migrate')

$ErrorActionPreference = 'Stop'
. "$PSScriptRoot/env.ps1"
$inventoryEnv = Join-Path $projectRoot 'deploy/inventory/.env'
$config = @{}
foreach ($line in Get-Content -LiteralPath $inventoryEnv) {
    if ($line -match '^([A-Z][A-Z0-9_]*)=(.*)$') { $config[$Matches[1]] = $Matches[2].Trim() }
}
$password = $config['INVENTORY_MIGRATION_PASSWORD']
$port = $config['INVENTORY_MYSQL_PORT']
if ($password -notmatch '^[a-f0-9]{64}$') { throw 'Invalid inventory migration password' }
if ($port -notmatch '^\d{1,5}$' -or [int]$port -lt 1 -or [int]$port -gt 65535) { throw 'Invalid inventory MySQL port' }

$preexisting = @{}
foreach ($name in @('FLYWAY_URL','FLYWAY_USER','FLYWAY_PASSWORD')) {
    $preexisting[$name] = [Environment]::GetEnvironmentVariable($name, 'Process')
}
Push-Location $projectRoot
try {
    & "$projectRoot/mvnw.cmd" -B -ntp -pl backend/contracts -am install
    if ($LASTEXITCODE -ne 0) { throw "Cannot prepare the local inventory contracts artifact, exit $LASTEXITCODE" }
    $env:FLYWAY_URL = "jdbc:mysql://127.0.0.1:$port/commerceflow_inventory?sslMode=DISABLED&allowPublicKeyRetrieval=true&connectTimeout=3000&socketTimeout=5000"
    $env:FLYWAY_USER = 'inventory_migrator'
    $env:FLYWAY_PASSWORD = $password
    & "$projectRoot/mvnw.cmd" -B -ntp -pl backend/inventory-service "flyway:$Action"
    if ($LASTEXITCODE -ne 0) { throw "Inventory migration command failed with exit $LASTEXITCODE" }
}
finally {
    foreach ($name in $preexisting.Keys) { [Environment]::SetEnvironmentVariable($name, $preexisting[$name], 'Process') }
    Pop-Location
}
