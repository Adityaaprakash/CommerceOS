# CommerceOS — Phase 4A Sign-Off (Stock Balances & Immutable Inventory Ledger)

- **Status:** **PHASE 4A ENGINEERING REMEDIATED & VERIFIED LOCALLY — CI REMEDIATION CHECKPOINT ON `main`**
- **Implementation Commit SHA:** `de857f117a8df7db11899ea1326e48653a05160a` (`main`, CI Run [`46816064780`](https://github.com/Adityaaprakash/CommerceOS/actions/runs/46816064780) `5/5` `success`)
- **Superseded Doc Commit SHA:** `20a2f95d89b39ae531c835001fadbe8ab34d87a6` (`main`, CI Run [`46817582333`](https://github.com/Adityaaprakash/CommerceOS/actions/runs/46817582333) failed on `ProblemDetailWebTests:81` random UUID `"bad"` hex collision)
- **Base Checkpoint:** `973c43d9ec6afa9f50ae73ac0d24f37e70f8ac67` (`main`, Phase 3 Closed)
- **Date:** `2026-12-02`

---

## 1. Delivered Scope & Business Rule Verification

| Rule / Requirement | Implementation & Database Guarantee | Verification Evidence |
|---|---|---|
| **`BR-INV-01` Balance & Availability Formula** | `inventory_items` separates sellable `on_hand`, `reserved`, `allocated`, and non-sellable `quarantine`; `available = on_hand - reserved - allocated >= 0` enforced in Java (`InventoryBalance`) and SQL (`chk_inventory_items_commitment_floor`) | `InventoryDomainUnitTests` (33 tests), `InventoryLedgerAndConcurrencyIntegrationTest` |
| **Single Active Location (`v1`)** | `V024__inventory_stock_locations.sql`: India state/GST & 6-digit PIN `CHECK`, partial unique index `uk_stock_locations_single_active ON (tenant_id) WHERE active = true`, atomic swap in `StockLocationService.activateStockLocation` | `CatalogMigrationUpgradeIntegrationTest`, `InventoryLedgerAndConcurrencyIntegrationTest` |
| **Immutable Ledger (`BR-INV-04`, `BR-INV-06`)** | `V026__inventory_stock_movements.sql`: all 13 `StockMovementType` transitions validated uniformly (`StockMovementDelta`), per-tenant unique `operation_key`, `FORCE RLS`, and `GRANT SELECT, INSERT ON TABLE public.stock_movements TO app_runtime` only | `PostgresRolesAndFlywayIntegrationTest`, `PostgresRlsAndContextIsolationIntegrationTest`, `CatalogMigrationUpgradeIntegrationTest` |
| **Idempotent Variant Stock Init** | `InventoryInitializationService`: subscribes to `VariantCreatedEvent` (when an active location exists; no-op otherwise) plus idempotent `ON CONFLICT DO NOTHING` concurrent init (`initializeAtActiveLocation` / `initializeAtLocation`) | `InventoryLedgerAndConcurrencyIntegrationTest` (`CountDownLatch` 4-thread race + repeated calls) |
| **Sorted Locking & Atomic Batches** | `InventoryMutationService`: canonical ascending `UUID` `ORDER BY id ASC FOR UPDATE` locking + conditional SQL balance floor + checked 32-bit math + single-TX ledger append | `InventoryLedgerAndConcurrencyIntegrationTest` (8-thread reserve race, opposite-order `[A,B]`/`[B,A]` batches, batch rollback) |
| **Ledger Reconciliation** | `InventoryReconciliationService`: read-only `ISOLATION_REPEATABLE_READ` MVCC snapshot verifying persisted balances vs summed `stock_movements` deltas and `INITIALIZE` presence | `InventoryLedgerAndConcurrencyIntegrationTest` (full lifecycle reconcile + `migration_owner` drift detection) |
| **RBAC & Read APIs (`BR-TEN-04`)** | Read-only `/api/v1/merchant/inventory`, `/api/v1/merchant/inventory/{inventoryId}`, `/api/v1/merchant/inventory/{inventoryId}/movements`, `/api/v1/merchant/stock-locations` gated by `INVENTORY_MANAGE` or `INVENTORY_FULFILMENT_ADJUST` (`OWNER`/`MANAGER`/`FULFILMENT` allow; `CATALOG`/`FINANCE`/Shopper/cross-tenant denied), keyset HMAC cursors, batched zero-N+1 catalog summary lookup | `InventoryLedgerAndConcurrencyIntegrationTest`, `OpenApiContractSyncTest` |

---

## 2. Database & Persistent Environment Verification (`V024`–`V026`)

- **Flyway Migrations (`26` total):** `V024__inventory_stock_locations.sql`, `V025__inventory_items.sql`, `V026__inventory_stock_movements.sql` applied atop `V001`–`V023` (LF line endings verified `0` CRLF across all SQL files).
- **FORCE ROW LEVEL SECURITY:** Dynamically verified across all **`29`** tenant-scoped tables in `public` (`PostgresRlsAndContextIsolationIntegrationTest`, 32/32 tests).
- **Persistent Local Compose Sync (`RUN_1` / `RUN_2`):**
  - Pre-upgrade `pg_dump` backup captured outside repository (`commerceos-v023-backup.sql`, `438,086` bytes).
  - `RUN_1` upgraded PostgreSQL `023 -> 026` (`/actuator/health` `200`), `RUN_2` restarted idempotently (`0` pending migrations, `/actuator/health` `200`).
  - Post-upgrade verification: `migrations = 26` (`latest = 026`), `force_rls_tables = 29`, `stock_locations = 0`, `inventory_items = 0`, `stock_movements = 0` (zero fabricated warehouse addresses or opening stock for `kitroom`/`loomcraft`), `app_runtime` privileges on `stock_movements` confirmed `SELECT = t`, `INSERT = t`, `UPDATE = f`, `DELETE = f`, `TRUNCATE = f`.

---

## 3. Explicit Out-of-Scope Boundaries Retained

Phase 4A strictly excludes:
- **Phase 4B:** `stock_reservations` table, checkout reservation port, `worker` hold-expiry reaper.
- **Phase 4C:** Merchant manual stock adjustment HTTP mutation endpoints and low-stock alert delivery.
- **Phase 4D+:** `customers`, `customer_addresses`, `privacy_requests`, pricing/GST rules, cart/checkout, orders, payments, or shipments.

---

## 4. Verification Totals

- **Backend:** `298/298` tests across `40` suites (`0` failures, `0` errors, `0` skipped), `0` Spotless/Checkstyle violations, `ModuleArchitectureTests` pass, `OpenApiContractSyncTest` pass, CycloneDX BOM (`181` components).
- **Frontend / Contracts:** `pnpm openapi:check`, `pnpm format:check`, `pnpm peers check`, `pnpm typecheck`, `pnpm lint`, `pnpm test` (`19/19` across `6` suites), `pnpm build` (6 workspace packages), `pnpm audit --audit-level=high` (`0` vulnerabilities).
- **Security Hygiene:** `gitleaks v8.30.1` (`17` commits + clean source directories = `0` leaks), `trivy v0.76.2` (`infrastructure/docker`, `compose.yaml`, `pnpm-lock.yaml`, `apps/backend/target/bom.json` = `0` findings), `git diff --check` clean, `apps/backend/mvnw` mode `100755`, `.env` untracked.
- **Remote GitHub Actions CI History & Remediation:**
  - **Implementation Run [`46816064780`](https://github.com/Adityaaprakash/CommerceOS/actions/runs/46816064780) (`de857f117a8df7db11899ea1326e48653a05160a`):** `5/5` jobs `completed` / `success` (`Workflow, Secret & Repo Hygiene` `143237860047`, `OpenAPI Contract & Client Drift` `143237859614`, `Frontend Quality, Types, Tests & Build` `143237859968`, `Backend Quality & PostgreSQL Tests` `143237860052`, `SCA, SBOM & Container Security` `143239783244`).
  - **Documentation Run [`46817582333`](https://github.com/Adityaaprakash/CommerceOS/actions/runs/46817582333) (`20a2f95d89b39ae531c835001fadbe8ab34d87a6`):** `3/5` passed, `Backend Quality & PostgreSQL Tests` (`143242984851`) failed, `SCA, SBOM & Container Security` (`143244790597`) skipped. Downloaded `backend-surefire-reports` (`15574355668`) established root cause: `ProblemDetailWebTests.uncaughtExceptionRedactsSqlCredentialsAndExceptionClassNames:81` failed because fallback UUID `"5aeef3a3-bad8-462c-9c83-242b5018dd4c"` randomly contained hexadecimal substring `"bad"`, tripping `not(containsString("bad"))` (`Test` timing/nondeterministic test assertion defect; zero inventory defects; `5/5` consecutive local stress runs of `InventoryLedgerAndConcurrencyIntegrationTest` + `298/298` `clean verify` passed).
  - **Remediation:** Replaced brittle `"bad"` substring assertion in `ProblemDetailWebTests.java` with non-hex `"header"` exclusion + strict lowercase UUID regex `^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$`, preserving full CRLF `X-Correlation-Id` rejection verification (`GlobalProblemExceptionHandler`).
- **Repository Governance & Next Phase:** `main protected: False` (`RULES_COUNT=0`); manual owner configuration of branch protection on `main` requiring all five CI checks remains outstanding per governance requirements (public repo supports enforcement without GitHub plan restriction). **Phase 4B (Sorted Atomic Reservations & Hold Expiry)** has not started.
