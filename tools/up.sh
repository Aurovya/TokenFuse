#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
if [[ ! -f .env ]]; then
  umask 077
  while IFS='=' read -r name _; do
    [[ -n "$name" ]] && printf '%s=%s\n' "$name" "$(openssl rand -base64 32)"
  done < .env.example > .env
fi
docker compose up -d --build
for port in 9080 9081; do
  curl -fsS --retry 45 --retry-connrefused --retry-delay 2 "http://127.0.0.1:$port/actuator/health"
done
echo "TokenFuse http://127.0.0.1:8088 · credentials in .env"
