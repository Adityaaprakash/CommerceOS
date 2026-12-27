#!/usr/bin/env sh
# CommerceOS isolated logical restore verification helper (LF endings required).
# Refuses to run unless TARGET_IS_DISPOSABLE=true is explicitly passed so persistent
# or production databases are never overwritten accidentally.
set -eu

: "${BACKUP_FILE:?BACKUP_FILE must be set}"
: "${SUM_FILE:=${BACKUP_FILE}.sha256}"
: "${TARGET_IS_DISPOSABLE:?Refusing restore unless TARGET_IS_DISPOSABLE=true}"
: "${PGHOST:?PGHOST must be set}"
: "${PGPORT:=5432}"
: "${PGDATABASE:?PGDATABASE must be set}"
: "${PGUSER:?PGUSER must be set}"

if [ "${TARGET_IS_DISPOSABLE}" != "true" ]; then
  echo "ABORT: TARGET_IS_DISPOSABLE must equal 'true'." >&2
  exit 1
fi

if [ -f "${SUM_FILE}" ]; then
  EXPECTED="$(awk '{print $1}' "${SUM_FILE}")"
  ACTUAL="$(sha256sum "${BACKUP_FILE}" | awk '{print $1}')"
  if [ "${EXPECTED}" != "${ACTUAL}" ]; then
    echo "ABORT: SHA-256 mismatch (expected=${EXPECTED} actual=${ACTUAL})" >&2
    exit 1
  fi
fi

# Preserves GRANT/REVOKE privileges by default; pre-create app_runtime
# (LOGIN NOSUPERUSER NOBYPASSRLS) on the disposable target database before restoring.
RESTORE_OPTS="--exit-on-error --no-owner"
if [ "${INCLUDE_PRIVILEGES:-true}" != "true" ]; then
  RESTORE_OPTS="${RESTORE_OPTS} --no-privileges"
fi

START_EPOCH="$(date +%s)"
# shellcheck disable=SC2086
pg_restore \
  ${RESTORE_OPTS} \
  --host="${PGHOST}" \
  --port="${PGPORT}" \
  --username="${PGUSER}" \
  --dbname="${PGDATABASE}" \
  "${BACKUP_FILE}"
END_EPOCH="$(date +%s)"
ELAPSED="$((END_EPOCH - START_EPOCH))"

echo "RESTORE_OK file=${BACKUP_FILE} elapsed_seconds=${ELAPSED}"
