# CommerceOS — Phase 7A Engineering Report (Manual Fulfilment & Dispatch Invoicing)

Date: `2026-12-09` | Branch: `main` (uncommitted working tree atop `287a9e0490159b6214f94a262d92e11e7ebba477` — see [CURRENT_STATE.md](./CURRENT_STATE.md)) | Scope: **Phase 7A only** (`7B`–`7E` not started)

---

## 1. Delivered Scope

Implemented manual order fulfilment (`fulfilment`), atomic physical dispatch inventory consumption (`inventory`), ADR-009 dispatch-time sequential GST invoicing, multi-page Unicode A4 PDF generation (`PDFBox 3.0.8`), private S3 PDF persistence with short-lived signed download URLs (`shared`/`platformops`), RBAC + shopper ownership endpoints (`orders`/`fulfilment`), OpenAPI/TypeScript SDK synchronization, and end-to-end PostgreSQL + S3 + concurrency + RLS verification.

---

## 2. Database Migration (`V044`) & Schema Invariants

- **Migration:** [`V044__fulfilment_shipments_and_invoices.sql`](../apps/backend/src/main/resources/db/migration/V044__fulfilment_shipments_and_invoices.sql) (pure LF; `V001`–`V043` unmodified).
- **`public.order_items`:** Adds `uk_order_items_tenant_id_order UNIQUE (tenant_id, id, order_id)` so child shipment/invoice items enforce both same-tenant and same-order integrity in PostgreSQL foreign keys.
- **`public.shipments` & `public.shipment_items`:**
  - Provider-neutral state machine (`DRAFT`, `PACKED`, `SHIPPED`, `DELIVERED`, `DELIVERY_EXCEPTION`, `RTO`, `RETURNED_TO_ORIGIN`), monotonic timestamp/actor constraints (`chk_shipments_state_fields`, `chk_shipments_timestamps`), `uk_shipments_tenant_id_order`, `uk_shipments_tenant_op_key`, `https://` tracking URL check, and `ENABLE`/`FORCE ROW LEVEL SECURITY`.
  - `shipment_items` enforces `quantity > 0`, `uk_shipment_items_shipment_item`, composite FK `(tenant_id, shipment_id, order_id)` -> `shipments`, and composite FK `(tenant_id, order_item_id, order_id)` -> `order_items`.
- **`public.invoices` & `public.invoice_items`:**
  - Supports `INVOICE` (`TAX_INVOICE`, `BILL_OF_SUPPLY`, `COMPOSITION_BILL_OF_SUPPLY`) and future Phase 7C `CREDIT_NOTE` (`original_invoice_id` composite FK).
  - Enforces exact tax breakdown (`tax_paise = cgst + sgst + utgst + igst`), `grand_total_paise = taxable_paise + tax_paise`, `uk_invoices_tenant_series_number`, partial unique `uk_invoices_tenant_shipment_invoice`, `snapshot jsonb`, operational `pdf_status` (`PENDING`, `READY`, `FAILED`), SHA-256 hex digest, byte length, and `FORCE ROW LEVEL SECURITY`.
  - **`trg_invoices_protect_financial_immutability` (`BEFORE UPDATE`):** Rejects any SQL update altering commercial identity, number, currency, monetary figures, snapshots, or issuance timestamps, while allowing operational `pdf_*` recovery updates (`version`, `updated_at`, `pdf_status`, `object_key`, `pdf_sha256`, `pdf_size_bytes`, `pdf_generated_at`, `pdf_last_error`).
- **Least-Privilege Runtime Role (`app_runtime`):**
  - `shipments` & `invoices`: `SELECT, INSERT, UPDATE` only (`DELETE`/`TRUNCATE`/`PUBLIC` revoked).
  - `shipment_items` & `invoice_items`: append-only `SELECT, INSERT` only.
  - All **`60/60`** tenant-scoped public tables enforce `ENABLE` + `FORCE ROW LEVEL SECURITY` (`PostgresRlsAndContextIsolationIntegrationTest`: `61/61` passed; `PostgresRolesAndFlywayIntegrationTest`: `8/8` passed).

---

## 3. Architectural Boundaries & Design Decisions

1. **Spring Modulith Compliance (`ModuleArchitectureTests`: `2/2`):**
   - `orders` owns `invoices`, `invoice_items`, and `sequence_counters`, exposing `OrderFulfilmentPort` and `OrderInvoiceService` (including `OrderInvoiceDtos`) without introducing cycles.
   - `fulfilment` owns `shipments` and `shipment_items` and declares explicit named-interface dependencies (`tenancy :: application`, `catalog :: application`, `inventory :: application`, `inventory :: domain`, `orders :: application`, `orders :: domain`, `shared :: *`).
2. **ADR-009 Per-Dispatch Sequential Invoice & Exact-Paise Allocation (`InvoiceAllocationPolicy`):**
   - Each dispatched shipment mints one sequential `INV-<FISCAL_SERIES>-NNNNN` number via `SequenceCounterJdbcRepository.nextInvoiceNumber` inside the same database transaction as shipment dispatch and inventory deduction; any failure rolls back `sequence_counters` cleanly with zero sequence gaps.
   - Across partial shipments of an order, each line is proportionally allocated (`RoundingMode.HALF_UP`) from remaining billable balances `(ordered - cancelled) - priorInvoiced`, assigning exact remainder on the final dispatch of each line. Order-level shipping, shipping discount, COD fee, and ancillary GST are billed **once** on the first dispatched invoice and `0` on subsequent dispatches so `SUM(invoices) == order` down to the exact paise.
3. **Physical Base + `OPTION_COMPONENT` Inventory Dispatch (`InventoryReservationService`):**
   - Packing (`DRAFT -> PACKED`) verifies active `ALLOCATED` reservation integrity without deducting stock or issuing an invoice.
   - Dispatching (`PACKED -> SHIPPED`) resolves inventory items for both base variants and all `OPTION_COMPONENT` add-ons, locks `inventory_items` in sorted ascending ID order, checks `allocated >= qty && on_hand >= qty`, and records append-only `StockMovementType.DISPATCH` (`referenceType = "SHIPMENT"`, deterministic `operation_key = "dispatch:" + shipmentId + ":" + inventoryId`).
   - Confirming delivery (`SHIPPED -> DELIVERED`) updates `delivered_qty`, transitions `orders.status` `PROCESSING -> COMPLETED` only when all consuming shipments are `DELIVERED`, performs zero stock deduction, and preserves COD `cod_collections.status` (`DUE` stays `DUE` until `6D` settlement endpoints collect/reconcile).
4. **Private S3 Invoice PDF Rendering & Off-Transaction Storage (`InvoicePdfRenderer`, `OrderInvoiceService`):**
   - Added Apache PDFBox `3.0.8` (`pom.xml`) and renders A4 single- and multi-page GST invoices (`LiberationSans-Regular.ttf` bundled TTF, safe control-character sanitization, INR `₹` rendering).
   - Added `StorageBucketPurpose.INVOICES` and optional `commerceos.storage.documents-bucket` (`application.yml`, `StorageProperties`, `S3StorageAdapter`), falling back to private `quarantineBucket` while keeping `createPresignedPostUpload` restricted strictly to `QUARANTINE`.
   - Best-effort PDF generation/upload runs **strictly after** the dispatch DB commit so transient rendering or S3 outages never roll back dispatch or consume duplicate invoice numbers; `GET` invoice endpoints recover `PENDING`/`FAILED` PDFs lazily on retry without minting a second invoice number or touching inventory, and issue 5-minute presigned S3 GET URLs.
5. **Monotonic Idempotency Completion Guard:**
   - Updated `IdempotencyRecordJdbcRepository.markCompleted` to use `GREATEST(created_at, :updatedAt)` so `chk_idempotency_records_timestamps` cannot fail under clock skew between injected service clocks and PostgreSQL `dbNow()`.

---

## 4. API Surface & Access Control Summary

- **Merchant Fulfilment (`MerchantFulfilmentController`, `/api/v1/merchant`):**
  - `POST /orders/{orderId}/shipments` (`ORDER_FULFIL_SHIP`, required `Idempotency-Key`, `201 Created` / `200 OK` replay)
  - `GET /orders/{orderId}/shipments` (`ORDER_FULFILMENT_VIEW`)
  - `GET /shipments/{shipmentId}` (`ORDER_FULFILMENT_VIEW`)
  - `POST /shipments/{shipmentId}/pack` (`ORDER_FULFIL_SHIP`)
  - `POST /shipments/{shipmentId}/dispatch` (`ORDER_FULFIL_SHIP`, optional carrier/AWB/`https://` trackingUrl)
  - `POST /shipments/{shipmentId}/deliver` (`ORDER_FULFIL_SHIP`)
- **Merchant & Shopper Invoices:**
  - `GET /api/v1/merchant/orders/{orderId}/invoice`, `/orders/{orderId}/invoices`, `/invoices/{invoiceId}` (`ORDER_VIEW`; `OWNER`, `MANAGER`, `FINANCE` allowed; `FULFILMENT` and `CATALOG` denied `403`).
  - `GET /api/v1/account/orders/{orderId}/invoice`, `/invoices` (`SHOPPER` session ownership checked; same-tenant Shopper B receives `404` anti-IDOR; DPDP-anonymized historical orders excluded `404`/`401` while merchant fiscal ledger retains invoice).
  - All invoice/shipment responses emit `Cache-Control: no-store`.
- **Generated Contracts:** Regenerated `packages/api-client/openapi/openapi.json`, `packages/api-client/src/generated/index.ts`, and `packages/api-client/src/generated/types.gen.ts`.

---

## 5. Verification Evidence

- **Full Backend Regression (`.\apps\backend\mvnw.cmd -f apps\backend\pom.xml -B -ntp clean verify`):**
  - **Tests:** **`564/564` passed across `96` Surefire suites (`0` failures, `0` errors, `0` skipped)**
  - **Key Suites:** `FulfilmentAndInvoiceDomainUnitTests` (`5/5`), `FulfilmentLifecycleAndConcurrencyIntegrationTest` (`4/4` with PostgreSQL + Redis + real `pgsty/silo` S3, anonymous `403` S3 rejection, concurrent shipment creation, concurrent same-shipment dispatch, shared-component multi-order contention, ADR-009 rollback sequence safety), `FulfilmentAndInvoiceSecurityIntegrationTest` (`2/2`), `PostgresRolesAndFlywayIntegrationTest` (`8/8`), `PostgresRlsAndContextIsolationIntegrationTest` (`61/61`, `60/60` `FORCE RLS`), `CatalogMigrationUpgradeIntegrationTest` (`1/1`), `PopulatedV042ToV043UpgradeIntegrationTest` (`1/1`), `ModuleArchitectureTests` (`2/2`), `OpenApiContractSyncTest` (`1/1`).
  - **Quality & Artifacts:** Spotless clean (`675` Java + `7` format files), Checkstyle `0` violations, CycloneDX SBOM `184` components (`apps/backend/target/bom.json`), repackaged boot JAR `101,263,195` bytes, `SQL_CRLF=0`, `OLD_MIG_TOUCHED=0`, `apps/backend/mvnw` mode `100755`.
- **Workspace & Contract Gates:**
  - `pnpm openapi:check` passed (`OpenApiContractSyncTest` `1/1`, zero client drift)
  - `pnpm format:check` passed
  - `pnpm -r peers check` passed
  - `pnpm typecheck` passed (`6` workspace projects)
  - `pnpm lint` passed
  - `pnpm test` passed (`19/19` across `6` Vitest projects)
  - `pnpm build` passed (`6` production builds)
  - `pnpm audit --audit-level=high` exit `0` (`1` low transitive dev advisory retained from prior baseline)

---

## 6. Unresolved Gates & Next Phase Readiness

- **Retained Open Gates (Unchanged):** `REAL_RAZORPAY_TEST_VERIFICATION_PENDING`; manual GitHub `main` branch protection (`MAIN_PROTECTED=False`); commercial & infra gates (`R-02..R-04`, `R-07`); India CA statutory review (`R-05`: provisional dispatch invoicing, `COMPOSITION` / HSN rules, future `7C` Credit Notes); persistent host Compose DB upgrade (`V043 -> V044`) remains unexecuted locally (Testcontainers fresh + populated upgrades passed to `V044`).
- **Out of Scope (`7B`–`7E`):** External courier adapters / Shiprocket (`7B`), returns / exchanges / credit-note workflows (`7C`), transactional notifications & retention workers (`7D`), analytics & exports (`7E`). Working tree remains uncommitted per execution instruction.
