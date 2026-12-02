# CommerceOS — Phase 4B Sign-Off (Sorted Atomic Stock Reservations & Hold Expiry)

- **Status:** **PHASE 4B COMPLETE — ALL ENGINEERING GATES VERIFIED (`5/5` REMOTE CI PASSED; MANUAL BRANCH PROTECTION PENDING)**
- **Phase 4B Implementation Commit SHA:** `fa2dc69235a99c1b0c58e1711a582864bde76c04` (`main`, CI Run [`46896357534`](https://github.com/Adityaaprakash/CommerceOS/actions/runs/46896357534) `5/5` `success`)
- **Base Phase 4A Commit SHA:** `123b8d191091de3f4b96600ee572b4a01d3c9aee` (`main`, CI Run [`46847797919`](https://github.com/Adityaaprakash/CommerceOS/actions/runs/46847797919) `5/5` `success`)
- **Branch / State:** `main` (synchronized with `origin/main`)
- **Date:** `2026-12-02`

---

## 1. Delivered Scope & Business Rule Verification

| Rule / Requirement | Implementation & Database Guarantee | Verification Evidence |
|---|---|---|
| **Global Sorted Lock Ordering (`BR-INV-02`)** | Strict global lock protocol: `1: stock_reservation_groups` (`INSERT ON CONFLICT (tenant_id, operation_key) DO NOTHING` + `FOR UPDATE`) -> `2: inventory_items` (`ORDER BY id ASC FOR UPDATE`) -> `3: stock_reservations` (`ORDER BY inventory_id ASC, id ASC FOR UPDATE` / `INSERT`) -> `4: stock_locations` (`ORDER BY id ASC FOR SHARE` on reserve only) | `StockReservationConcurrencyAndIsolationIntegrationTest` (18 scenarios including lock-inversion test across `InventoryMutationService` + `StockLocationService.activateStockLocation` + `reserve`/`release`, `5/5` consecutive stress runs, zero `40P01` deadlocks) |
| **Zero Overselling & Atomic Multi-Item + Physical Add-Ons (`BR-INV-02`)** | `InventoryReservationService.reserve` expands base SKUs and physical `OPTION_COMPONENT` add-on requirements via `CatalogReadFacade.validateProductConfiguration`, verifies active/non-archived SKUs and checked 32-bit math (`ReservationDemand.multiplyQuantitySafely`), deduplicates shared component/base demands per `inventoryId`, and applies `RESERVE` ledger entries atomically via `InventoryMutationService` | `ReservationDomainUnitTests`, `StockReservationLifecycleAndWorkerIntegrationTest` |
| **Whole-Reservation Idempotency (`request_hash`) After Mutable Changes** | Pre-lookup of `stock_reservation_groups(tenant_id, operation_key)` backed by immutable SHA-256 `ReservationDemand.computeCanonicalCommandHash` returns original `ReservationResult` across product archival, variant/add-on deactivation or unbinding, stock location swaps, TTL edits, and terminal (`ALLOCATED`/`RELEASED`/`EXPIRED`) transitions without TTL refresh or duplicate rows/movements; mismatched payloads return `409 CONFLICT` | `ReservationDomainUnitTests`, `StockReservationLifecycleAndWorkerIntegrationTest` (`idempotentReplaySurvivesMutableCatalogAndLocationAndTtlChanges`, `terminalReplaySuspendedTenantContinuityAndReconciliationDriftDetection`), `StockReservationConcurrencyAndIsolationIntegrationTest` (Scenarios 10 & 11) |
| **PostgreSQL Clock & Configurable Hold TTL (`BR-INV-03`)** | `tenant_settings.reservation_ttl_minutes` (`DEFAULT 15`, `CHECK BETWEEN 5 AND 30`), `ReservationTtlPolicy`, `SELECT clock_timestamp()` expiry fence checked in `allocate` *after* acquiring Rank 1 + Rank 2 locks (`!dbNow.isBefore(expiresAt)` rejects with `409 INVALID_TRANSITION` without mutating stock) | `StockReservationLifecycleAndWorkerIntegrationTest`, `StockReservationConcurrencyAndIsolationIntegrationTest` (Scenario 14 lock-wait across boundary), `CatalogMigrationUpgradeIntegrationTest` |
| **Worker Hold Expiry (`FOR UPDATE SKIP LOCKED`) & Continuity** | `ReservationExpiryProcessor` + `WorkerReservationExpiryScheduler` (`@Profile("worker")` + `scheduling-enabled=true` only, absent in `api`), cursor-paginated over `TenantDirectory.findContinuityTenantIds` (`ACTIVE`, `RESTRICTED`, `SUSPENDED`, `ARCHIVED`), independent `REQUIRES_NEW` per-group transactions claiming via `expires_at <= clock_timestamp() FOR UPDATE SKIP LOCKED`, using partial expiry indexes `idx_stock_res_groups_expiry` & `idx_stock_reservations_expiry` | `ExecutionProfileAndSpiTests`, `StockReservationLifecycleAndWorkerIntegrationTest` (batching, failure isolation, suspended-tenant continuity, `EXPLAIN` plan check), `StockReservationConcurrencyAndIsolationIntegrationTest` (Scenarios 12 & 13) |
| **Hold Release & Reconciliation (`BR-INV-01`, `BR-INV-06`)** | `release` returns `reserved` cleanly via `RESERVE_RELEASE` even if stock location was later deactivated; `InventoryReconciliationService.reconcileTenantReservations(UUID)` checks `inventory_items.reserved == SUM(ACTIVE stock_reservations.quantity)` and group/line consistency under `ISOLATION_REPEATABLE_READ` without masking unbacked reserved stock (`unbackedReservedWithoutHolds` / `balanced() == false`) | `StockReservationLifecycleAndWorkerIntegrationTest` (drift detection + deactivated-location release), `StockReservationConcurrencyAndIsolationIntegrationTest` (Scenario 15) |

---

## 2. Acceptance Matrix Reconciliation (`4B-01` – `4B-90` Critical Gate Review)

| Gate Area | Status | Verified Basis |
|---|---|---|
| Whole-reservation idempotent replay (`4B-01..4B-15`) | **PASS** | Command-level SHA-256 `computeCanonicalCommandHash` pre-check returns exact replay across mutable catalog/location/TTL/terminal states; conflicting payload throws `409 CONFLICT`; no TTL refresh or duplicate writes (`StockReservationLifecycleAndWorkerIntegrationTest`, `StockReservationConcurrencyAndIsolationIntegrationTest` Scen. 10–11) |
| Group atomicity & outer TX participation (`4B-16..4B-25`) | **PASS** | Single `PROPAGATION_REQUIRED` transaction binds group, lines, balances, and `stock_movements`; component shortage and outer caller exception roll back all rows atomically (`StockReservationLifecycleAndWorkerIntegrationTest`) |
| Global lock ordering & cross-resource interactions (`4B-26..4B-42`) | **PASS** | Verified static lock graph across `StockLocationService` (`tenants -> stock_locations`), `InventoryMutationService` (`inventory_items id ASC`), `InventoryInitializationService`, `InventoryReservationService` (`1 -> 2 -> 3 -> 4`), `ReservationExpiryProcessor`, and implicit FK `KEY SHARE` locks; `5/5` consecutive stress iterations (Scen. 1–17 + lock-inversion barrier) passed with zero `40P01` |
| Reservation-to-order traceability (`4B-43..4B-48`) | **PASS** | `V027` retains nullable `order_id`, `order_item_id`, `order_item_addon_id` until Phase `6A` attaches composite FKs; multi-item shared-SKU/partial-dispatch attribution lives on Phase `6A` `order_items` / `order_item_addons` while `stock_reservations` aggregates per `(tenant_id, reservation_id, inventory_id)` (`uk_stock_reservations_group_inventory`) |
| Exact PostgreSQL `clock_timestamp()` boundary (`4B-49..4B-58`) | **PASS** | `allocate` acquires Rank 1 + Rank 2 locks, evaluates `SELECT clock_timestamp()`, rejects `!dbNow.isBefore(expiresAt)` with `409 INVALID_TRANSITION`, and mutates zero balances across simulated Rank-2 lock waits crossing expiry (`Scenario 14`) |
| Multiple-worker claiming, restart recovery & tenant continuity (`4B-59..4B-72`) | **PASS** | `FOR UPDATE SKIP LOCKED` across concurrent workers processes each due group once (`Scenario 13`); restart/backlog drains deterministically (`perTenantBatchSize = 2`); `findContinuityTenantIds` polls `ACTIVE`, `RESTRICTED`, `SUSPENDED`, `ARCHIVED` without stranding holds; `JdbcTenantTransactionExecutor` clears `TenantContextHolder` in `finally` |
| `api` vs `worker` profile isolation (`4B-73..4B-78`) | **PASS** | `ExecutionProfileAndSpiTests` verifies `WorkerReservationExpiryScheduler` absent in `api` profile and active (`1` bean) in `worker` profile |
| Reservation reconciliation & DB runtime privileges (`4B-79..4B-90`) | **PASS** | `REPEATABLE_READ` `reconcileTenantReservations` flags unbacked positive `reserved` (`unbackedReservedWithoutHolds`) and group/line mismatches (`balanced() == false`); `app_runtime` granted `SELECT, INSERT, UPDATE` only (no `DELETE`/`TRUNCATE`) on `31` `FORCE RLS` tables |

---

## 3. Closure Audit Remediations & Deferred Downstream Contracts

- **Audit Remediation 1 (Idempotency Replay Stability):** Moved `operationKey` lookup ahead of mutable catalog/location/variant eligibility validation in `InventoryReservationService.reserve` and introduced `ReservationDemand.computeCanonicalCommandHash` so replays succeed even after product archival, variant/add-on deactivation, active location replacement, TTL changes, or terminal transitions (`ALLOCATED`/`RELEASED`/`EXPIRED`), while keeping fresh eligibility enforcement intact for new `operationKey`s. Ordered `insertLines` (Rank 3) before `verifyLocationsActiveUnderShareLock` (Rank 4) for strict `1 -> 2 -> 3 -> 4` alignment.
- **Audit Remediation 2 (Worker Continuity):** Added `TenantDirectory.findContinuityTenantIds` / `TenancyJdbcRepository.findContinuityTenantIds` (`ACTIVE`, `RESTRICTED`, `SUSPENDED`, `ARCHIVED`) for `WorkerReservationExpiryScheduler` so expired holds on suspended/archived tenants cannot remain stranded.
- **Audit Remediation 3 (Reconciliation Clarity):** Renamed `ItemReservationReconciliation` flag from `legacyReservedWithoutHolds` to `unbackedReservedWithoutHolds` so positive `reserved` without active hold rows is explicitly surfaced as drift (`balanced() == false`).
- **Deferred Integration Contracts:**
  - **Phase 6A (`orders` & checkout):** Attaches scoped composite FKs from `stock_reservation_groups(tenant_id, order_id)` and `stock_reservations(tenant_id, order_id, order_item_id, order_item_addon_id)` to `orders`, `order_items`, and `order_item_addons`, persisting per-item/per-addon quantities on `order_items` / `order_item_addons`.
  - **Phase 6B (payment retry):** Re-validates active reservation TTL (`expires_at > clock_timestamp()`) prior to gateway order initiation/retry.
  - **Phase 6C (late-capture recovery):** Evaluates expired/released reservation recovery under `BR-INV-05` & `ADR-011` with audited coupon overage or automatic refund if stock is unavailable.

---

## 4. Database, Persistent Upgrade & Verification Totals

- **Flyway & RLS:** `27` SQL migrations (`V001`–`V027`, `SQL_CRLF_COUNT=0`), `31` `FORCE RLS` tenant-scoped tables, `app_runtime` privileges on `stock_reservation_groups` and `stock_reservations` confirmed `SELECT=true, INSERT=true, UPDATE=true, DELETE=false, TRUNCATE=false`.
- **Persistent Compose PostgreSQL Sync (`RUN_1` / `RUN_2`):** Pre-upgrade backup (`commerceos-v026-backup.sql`, `201,268` bytes); `RUN_1` upgraded `026 -> 027` (`/actuator/health` `200`); `RUN_2` idempotent restart (`/actuator/health` `200`); post-upgrade check `MIGRATIONS=27|MAX=027`, `FORCE_RLS_TABLES=31`, `TTL_VALUES=kitroom:15,loomcraft:15`, `GROUPS=0`, `LINES=0` (note: local Compose `clamav` container remains exited/stopped after media-scan headroom conservation while `postgres`, `redis`, and `minio` are healthy; Testcontainers media tests run hermetic ClamAV `1.5.5` directly).
- **Backend:** `315/315` tests passed across `43` suites (`0` failures, `0` errors, `0` skipped), `5/5` consecutive stress runs of `StockReservationConcurrencyAndIsolationIntegrationTest` passed (`5/5` tests each, zero `40P01`), `0` Spotless/Checkstyle violations across `349` Java files, `ModuleArchitectureTests` pass, `OpenApiContractSyncTest` pass, CycloneDX BOM (`181` components).
- **Frontend / Contracts / Security:** `pnpm openapi:check`, `pnpm format:check`, `pnpm peers check`, `pnpm typecheck`, `pnpm lint`, `pnpm test` (`19/19` across `6` suites), `pnpm build` (`6` packages), `pnpm audit --audit-level=high` (`0` vulnerabilities), `gitleaks v8.30.1` (`20` git commits + tracked source dirs = `0` leaks), `trivy v0.76.2` (`infrastructure/docker`, `pnpm-lock.yaml`, `bom.json` = `0` HIGH/CRITICAL), `.env` untracked, `apps/backend/mvnw` `100755`.
- **Remote GitHub Actions CI (`fa2dc69235a99c1b0c58e1711a582864bde76c04`, Run [`46896357534`](https://github.com/Adityaaprakash/CommerceOS/actions/runs/46896357534)):** `5/5` jobs `completed` / `success`:
  - `Workflow, Secret & Repo Hygiene` (ID `143513706366`): `success`
  - `OpenAPI Contract & Client Drift` (ID `143513706894`): `success`
  - `Frontend Quality, Types, Tests & Build` (ID `143513706802`): `success`
  - `Backend Quality & PostgreSQL Tests` (ID `143513707006`): `success`
  - `SCA, SBOM & Container Security` (ID `143516260598`): `success`
- **Governance & Next Phase:** `main` branch protection remains `protected: false` (`RULES_COUNT=0` — manual owner setup pending); **Phase 4C (Inventory Adjustments & Low-Stock Alerts)** is ready to start cleanly and has not been implemented.
