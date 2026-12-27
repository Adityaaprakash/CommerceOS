#!/usr/bin/env sh
# CommerceOS logical PostgreSQL backup helper (LF endings required).
# Writes a timestamped custom-format dump + SHA-256 checksum OUTSIDE the git repo.
# Never prints or logs database passwords.
set -eu

: "${PGHOST:?PGHOST must be set}"
: "${PGPORT:=5432}"
: "${PGDATABASE:?PGDATABASE must be set}"
: "${PGUSER:?PGUSER must be set}"
: "${BACKUP_DIR:?BACKUP_DIR must be set (outside repository)}"
: "${BACKUP_LABEL:=manual}"

mkdir -p "$BACKUP_DIR"
STAMP="$(date -u +%Y%m%dT%H%M%SZ)"
OUT_FILE="${BACKUP_DIR}/commerceos-${BACKUP_LABEL}-${STAMP}.dump"
SUM_FILE="${OUT_FILE}.sha256"

# Preserves GRANT/REVOKE privileges by default so app_runtime least-privilege grants
# remain intact on restore into a target database where app_runtime already exists.
DUMP_OPTS="--format=custom --no-owner"
if [ "${INCLUDE_PRIVILEGES:-true}" != "true" ]; then
  DUMP_OPTS="${DUMP_OPTS} --no-privileges"
fi

echo "Starting logical backup to ${OUT_FILE} (utc=${STAMP})..."
# shellcheck disable=SC2086
pg_dump \
  ${DUMP_OPTS} \
  --file="${OUT_FILE}" \
  --host="${PGHOST}" \
  --port="${PGPORT}" \
  --username="${PGUSER}" \
  --dbname="${PGDATABASE}"

sha256sum "${OUT_FILE}" > "${SUM_FILE}"
pg_restore --list "${OUT_FILE}" > /dev/null
BYTES="$(wc -c < "${OUT_FILE}" | tr -d ' ')"
echo "BACKUP_OK file=${OUT_FILE} bytes=${BYTES} sha256=$(awk '{print $1}' "${SUM_FILE}")"
