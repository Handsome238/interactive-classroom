$ErrorActionPreference = 'Stop'
$projectRoot = Split-Path -Parent $PSScriptRoot
Push-Location $projectRoot
try {
  node tools/check-contract.mjs
  if ($LASTEXITCODE -ne 0) { throw 'Contract check failed' }
  node --test tools/answer-audit.test.mjs tools/teacher-paints.test.mjs tools/check-load-report.test.mjs
  if ($LASTEXITCODE -ne 0) { throw 'Audit and paint tests failed' }
  Push-Location backend
  try { & .\mvnw.cmd -B -ntp verify; if ($LASTEXITCODE -ne 0) { throw 'Backend check failed' } } finally { Pop-Location }
  Push-Location frontend
  try {
    & npm.cmd ci --no-fund --no-audit
    if ($LASTEXITCODE -ne 0) { throw 'npm ci failed' }
    foreach ($step in @('api:check','build','test')) { & npm.cmd run $step; if ($LASTEXITCODE -ne 0) { throw "$step failed" } }
  } finally { Pop-Location }
} finally { Pop-Location }
