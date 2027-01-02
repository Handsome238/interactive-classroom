#!/usr/bin/env sh
set -eu
cd "$(dirname "$0")/.."
node tools/check-contract.mjs
node --test tools/answer-audit.test.mjs tools/teacher-paints.test.mjs tools/check-load-report.test.mjs
(cd backend && ./mvnw -B -ntp verify)
(cd frontend && npm ci --no-fund --no-audit && npm run api:check && npm run build && npm test)
