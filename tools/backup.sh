#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
umask 077
mkdir -p target
file="target/ops-$(date -u +%Y%m%dT%H%M%SZ).sql"
set -C
docker compose exec -T db sh -c 'MYSQL_PWD="$MARIADB_PASSWORD" mariadb-dump --single-transaction --skip-lock-tables -u tokenfuse tokenfuse_ops' > "$file"
echo "$file"
