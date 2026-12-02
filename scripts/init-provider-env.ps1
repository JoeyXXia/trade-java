$ErrorActionPreference='Stop'
$providerRoot=Join-Path (Split-Path $PSScriptRoot) 'deploy/provider'
$providerEnv=Join-Path $providerRoot '.env'
if(Test-Path -LiteralPath $providerEnv){throw 'Provider environment already exists; refusing to overwrite'}
function New-ProviderSecret { return [Convert]::ToHexString([Security.Cryptography.RandomNumberGenerator]::GetBytes(32)).ToLowerInvariant() }
$lines=@('PROVIDER_MYSQL_PORT=13307',('PROVIDER_MYSQL_ROOT_PASSWORD='+(New-ProviderSecret)),('PROVIDER_MIGRATION_PASSWORD='+(New-ProviderSecret)),('PROVIDER_APP_PASSWORD='+(New-ProviderSecret)),('PROVIDER_SIGNING_KEY_BASE64='+[Convert]::ToBase64String([Security.Cryptography.RandomNumberGenerator]::GetBytes(64))))
[IO.File]::WriteAllLines($providerEnv,$lines,[Text.UTF8Encoding]::new($false))
Write-Output 'Created ignored provider environment; no credentials displayed.'
