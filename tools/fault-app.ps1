param([ValidateSet('app-a','app-b')][string]$Instance='app-a', [ValidateSet('stop','start')][string]$Action='stop')
$ErrorActionPreference='Stop'
Push-Location (Split-Path -Parent $PSScriptRoot)
try { docker compose $Action $Instance; if ($LASTEXITCODE -ne 0) { throw 'Docker action failed' } } finally { Pop-Location }
