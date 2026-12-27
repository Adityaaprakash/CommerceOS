# CommerceOS — PostgreSQL, Redis, Object Storage & ClamAV Production Policy (`10P.2`)

Last updated: `2026-12-27` | Related: `ADR-002`, `ADR-013`, `R-05`, `R-07`, `PITR-01`.

---

## 1. Managed PostgreSQL 16 Policy

- **Role Separation (Mandatory — mirror `infrastructure/docker/postgres/01-init-roles.sh`):**
  - `commerceos_admin` / RDS master: Break-glass DDL & provisioning only; **never** used by API, worker, or Flyway routine deploys.
  - `migration_owner`: `NOSUPERUSER`, `NOBYPASSRLS`, owns `public` schema & `flyway_schema_history`; **only** injected into the serialized one-shot `migrate` job (`COMMERCEOS_FLYWAY_ENABLED=true`).
  - `app_runtime`: `NOSUPERUSER`, `NOBYPASSRLS`, zero DDL, zero `TRUNCATE`, zero `DELETE` on financial/audit/ledger tables; used by `api` and `worker`.
  - `rls_lookup_owner`: `NOLOGIN`, owns pre-tenant `SECURITY DEFINER` lookup functions (`SET search_path = pg_catalog, public`, `REVOKE ALL FROM PUBLIC`).
- **RLS Preservation:** All `80` tenant-scoped tables maintain `FORCE ROW LEVEL SECURITY`. Any new migration must pass `PostgresRlsAndContextIsolationIntegrationTest` and `PostgresRolesAndFlywayIntegrationTest`.
- **TLS:** Production `COMMERCEOS_DB_URL` MUST specify `sslmode=require` (upgrade to `sslmode=verify-full` with provider CA bundle).
- **Connection Pooling Budget:** `max_connections` on managed PG must exceed `(apiReplicas * apiPoolMax) + (workerReplicas * workerPoolMax) + 10` (migrations/admin/monitoring headroom). Default pilot sizing: `1 api * 12 + 1 worker * 12 + 10 = 34 <= max_connections`.
- **Serialized Migrations:** `application-prod.yml` forces `spring.flyway.enabled=false`. Always execute `docker compose -f compose.prod.yaml --profile migrate run --rm migrate` (with a fresh verified backup taken first) **before** starting updated `api`/`worker` containers.
- **PITR & Backups:** Managed PITR target `RPO <= 1h`, `RTO <= 4h`, retention `>= 7–30d` (confirm statutory invoice retention under `R-05`). Store daily logical `pg_dump` backups + SHA-256 checksums off-host (`infrastructure/deployment/pg-backup.sh`; preserves `GRANT`/`REVOKE` privileges by default, requiring `app_runtime` pre-created as `NOSUPERUSER NOBYPASSRLS` on restore).

---

## 2. Managed Redis 7 Policy

- Private VPC/subnet only — zero public IP.
- `AUTH` password required + TLS enabled (`COMMERCEOS_REDIS_SSL_ENABLED=true`).
- Eviction policy: `allkeys-lru` (Redis holds disposable cache and sliding-window rate-limit counters — never authoritative financial truth).
- All keys remain tenant-namespaced.
- In `prod`, **all** sensitive rate limiters (`auth`, `search`, `checkout/quote`, `coupon-probe`, `orders`, `payments`, `shipping`) enforce `FAIL_CLOSED` (`503`) during Redis outage rather than disabling brute-force protection.

---

## 3. Private S3-Compatible Object Storage Policy (4 Strictly Distinct Buckets)

`application-prod.yml` + `StorageStartupValidator` require **4 non-blank, distinct bucket names** (zero silent fallback to quarantine):

| Bucket Purpose                               | Variable                          | Public Access                                     | Versioning        | Encryption        | Retention / Lifecycle                                               |
| -------------------------------------------- | --------------------------------- | ------------------------------------------------- | ----------------- | ----------------- | ------------------------------------------------------------------- |
| **Quarantined raw uploads**                  | `COMMERCEOS_S3_BUCKET_QUARANTINE` | **Blocked**                                       | Recommended       | SSE-KMS / AES-256 | Expire unpromoted raw uploads (`7d`)                                |
| **Safe processed product media derivatives** | `COMMERCEOS_S3_BUCKET_MEDIA`      | **Blocked** (served via authorized app/CDN proxy) | **Enabled**       | SSE-KMS / AES-256 | Retain while referenced + backup                                    |
| **Invoices, credit notes & return evidence** | `COMMERCEOS_S3_BUCKET_DOCUMENTS`  | **Blocked**                                       | **Enabled**       | SSE-KMS / AES-256 | Align statutory GST retention (`R-05`, typically `8+` yrs invoices) |
| **Finance CSV export artifacts**             | `COMMERCEOS_S3_BUCKET_EXPORTS`    | **Blocked**                                       | Off (short-lived) | SSE-KMS / AES-256 | Application `artifact-ttl=24h` + S3 `7d` safety lifecycle           |

- Presigned download URLs expire strictly `<= 5 minutes` (`exports.signed-url-ttl: 5m`) and act as temporary bearer links until expiry.
- **Object Storage DR (Separate from PostgreSQL!):** PostgreSQL stores object keys/metadata only. Restoring PG without restoring S3 buckets yields broken downloads/images. Enable bucket versioning + cross-region/backup replication before real merchant data (`PITR-01`).

---

## 4. ClamAV Malware Scanner Policy

- Runs strictly on `internal_net` (`:3310`, zero host/public port).
- Production runs `CLAMAV_NO_FRESHCLAM=false` with `FRESHCLAM_CHECKS=4` (signature updates every ~6h) and persistent volume `pilot_clamav_data`.
- Memory reservation: `>= 1280m`, hard limit `2048m`.
- **Fail-Closed Outage Policy:** If ClamAV is unreachable or times out (`3s` connect / `15s` read), uploads **stay quarantined** (`QUARANTINED`/scan-failed) and are **never** decoded or promoted to `media`/`documents`. Monitor `clamdcheck.sh` healthcheck and alert immediately.
