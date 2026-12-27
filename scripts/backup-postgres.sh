#!/bin/sh
set -eu

# Automated PostgreSQL backup with atomic write, SHA-256 checksum, verification,
# and retention pruning.
BACKUP_DIR="${BACKUP_DIR:-/backups}"
POSTGRES_HOST="${POSTGRES_HOST:-postgres}"
POSTGRES_PORT="${POSTGRES_PORT:-5432}"
POSTGRES_DB="${POSTGRES_DB:-releaselens}"
POSTGRES_USER="${POSTGRES_USER:-releaselens}"
BACKUP_RETENTION_DAYS="${BACKUP_RETENTION_DAYS:-7}"

if [ -z "${PGPASSWORD:-}" ] && [ -n "${POSTGRES_PASSWORD:-}" ]; then
  export PGPASSWORD="$POSTGRES_PASSWORD"
fi

mkdir -p "$BACKUP_DIR"
timestamp="$(date -u +%Y%m%dT%H%M%SZ)"
target="${BACKUP_DIR}/${POSTGRES_DB}-${timestamp}.dump"
tmp="${target}.tmp"

cleanup() {
  rm -f "$tmp"
}
trap cleanup EXIT

pg_dump \
  --host="$POSTGRES_HOST" \
  --port="$POSTGRES_PORT" \
  --username="$POSTGRES_USER" \
  --dbname="$POSTGRES_DB" \
  --format=custom \
  --compress=6 \
  --no-owner \
  --no-acl \
  --file="$tmp"

pg_restore --list "$tmp" >/dev/null
mv "$tmp" "$target"
sha256sum "$target" > "${target}.sha256"

# Prune expired backups and checksum files.
find "$BACKUP_DIR" -maxdepth 1 -type f \( -name "${POSTGRES_DB}-*.dump" -o -name "${POSTGRES_DB}-*.dump.sha256" \) \
  -mtime +"$BACKUP_RETENTION_DAYS" -delete

printf '{"event":"postgres_backup_completed","file":"%s","retentionDays":%s}\n' "$target" "$BACKUP_RETENTION_DAYS"
