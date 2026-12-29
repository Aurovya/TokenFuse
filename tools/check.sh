#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
export WEB_URL=http://127.0.0.1:8088
export CONSOLE_URL=$WEB_URL RELAY_URL=$WEB_URL STUB_URL=http://127.0.0.1:8082
node --env-file=.env tools/check.mjs
cd web
node --env-file=../.env node_modules/@playwright/test/cli.js test
