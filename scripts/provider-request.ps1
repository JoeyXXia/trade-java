#Requires -Version 7.0
param([ValidateSet('GET','PUT','POST')][string]$Method='GET',
 [Parameter(Mandatory)][ValidatePattern('^/api/provider/intents/[A-Za-z0-9_-]{1,64}(/(pay|close))?$')][string]$Path,
 [string]$Body='', [ValidateRange(1,65535)][int]$Port=8081, [string]$EnvFile, [switch]$AsJson)
$ErrorActionPreference='Stop'
$Method=$Method.ToUpperInvariant()
$providerRoot=Split-Path $PSScriptRoot
$file=if($EnvFile){$EnvFile}else{Join-Path $providerRoot 'deploy/provider/.env'}
$config=@{};foreach($line in Get-Content -LiteralPath $file){if($line -match '^([A-Z][A-Z0-9_]*)=(.*)$'){$config[$Matches[1]]=$Matches[2].Trim()}}
$key=[Convert]::FromBase64String($config['PROVIDER_SIGNING_KEY_BASE64']);if($key.Length -lt 32){throw 'Provider key too short'}
$bytes=[Text.Encoding]::UTF8.GetBytes($Body);$hash=[Convert]::ToHexString([Security.Cryptography.SHA256]::HashData($bytes)).ToLowerInvariant()
$timestamp=[DateTimeOffset]::UtcNow.ToUnixTimeSeconds();$nonce=[Guid]::NewGuid().ToString()
$canonical="request-v1`n$Method`n$Path`n$timestamp`n$nonce`n$hash"
$mac=[Security.Cryptography.HMACSHA256]::new($key)
try{$signature=[Convert]::ToHexString($mac.ComputeHash([Text.Encoding]::UTF8.GetBytes($canonical))).ToLowerInvariant()}finally{$mac.Dispose();[Array]::Clear($key,0,$key.Length)}
$headers=@{'X-Provider-Timestamp'=[string]$timestamp;'X-Provider-Nonce'=$nonce;'X-Provider-Signature'=$signature}
$arguments=@{Method=$Method;Uri=("http://127.0.0.1:"+$Port+$Path);Headers=$headers;ContentType='application/json';TimeoutSec=10}
if($bytes.Length){$arguments.Body=$bytes}
$result=Invoke-RestMethod @arguments
if($AsJson){$result|ConvertTo-Json -Depth 10 -Compress}else{$result}
