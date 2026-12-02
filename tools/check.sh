#!/usr/bin/env sh
set -eu
cd "$(dirname "$0")/.."
node tools/check-contract.mjs
(cd backend && ./mvnw -B -ntp verify)
(cd frontend && npm ci --no-fund --no-audit && npm run api:check && npm run build && npm test)
