#Requires -Version 7.0
$ErrorActionPreference = 'Stop'
$inventoryEnv = Join-Path (Split-Path $PSScriptRoot) 'deploy/inventory/.env'
$lines = @('INVENTORY_MYSQL_PORT=13308')
foreach ($key in @('INVENTORY_MYSQL_ROOT_PASSWORD', 'INVENTORY_MIGRATION_PASSWORD', 'INVENTORY_APP_PASSWORD', 'INVENTORY_COMMAND_TOKEN')) {
    $secret = [Convert]::ToHexString([Security.Cryptography.RandomNumberGenerator]::GetBytes(32)).ToLowerInvariant()
    $lines += "$key=$secret"
}
$stream = [IO.File]::Open($inventoryEnv, [IO.FileMode]::CreateNew)
try {
    $writer = [IO.StreamWriter]::new($stream, [Text.UTF8Encoding]::new($false), 1024, $true)
    try { $writer.WriteLine(($lines -join "`n")) }
    finally { $writer.Dispose() }
}
finally { $stream.Dispose() }
Write-Output 'Created ignored inventory configuration.'
