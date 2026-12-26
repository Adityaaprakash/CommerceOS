# CommerceOS — Phase 9F Report (Merchant Analytics, Charts & Asynchronous Exports)

Last updated: 2026-12-26 | Baseline entering 9F: **Phase 9E (`9E.1`–`9E.6`) COMPLETE & CI-VERIFIED (`fe1843c` / CI `51916923548` `5/5` Passed)**

## Backend Contract Audit Matrix (Phase 7E Reuse — Zero Backend Production Changes)

| Endpoint | Method | Permission | Request / Response DTO | MFA | Pagination | Checkpoint |
|---|---|---|---|---|---|---|
| `/api/v1/merchant/analytics` | `GET` | `FINANCE_EXPORT` | Query: `startDate`, `endDate`, `timezone` (`UTC`\|`Asia/Kolkata`), `currency` (`INR`), `metric` -> `MerchantAnalyticsResponse` | Enrolled MFA | Bounded window (default `30` days, max `93` days) | `9F.1`, `9F.2` |
| `/api/v1/merchant/exports` | `POST` | `FINANCE_EXPORT` | Header `Idempotency-Key` + `CreateMerchantExportRequest` (`SALES`\|`INVENTORY`\|`TAX`) -> `202` `MerchantExportJobResponse` | Fresh Step-Up MFA (`requireStepUpPermission`) | N/A | `9F.3` |
| `/api/v1/merchant/exports` | `GET` | `FINANCE_EXPORT` | Query: `type`, `status`, `cursor`, `limit` (`<= 100`) -> `MerchantExportPageResponse` | Enrolled MFA | HMAC keyset cursor | `9F.3` |
| `/api/v1/merchant/exports/{exportId}` | `GET` | `FINANCE_EXPORT` | `MerchantExportJobResponse` | Enrolled MFA | N/A | `9F.3` |
| `/api/v1/merchant/exports/{exportId}/download` | `GET` | `FINANCE_EXPORT` | `MerchantExportDownloadResponse` | Fresh Step-Up MFA | N/A | Reserved for `9F.4` |

---

## 9F.1 — Analytics Workspace, Four Authoritative KPI Cards, Reporting Window & Timezone Controls

- **Scope:** Replaced the `/analytics` placeholder with lazy `AnalyticsPage` (`/analytics`) behind `RequireRoutePermission routeId="analytics"` (`FINANCE_EXPORT`), directly consuming `GET /api/v1/merchant/analytics` via generated `@commerceos/api-client` DTOs with **zero backend Java or Flyway changes** (`DATABASE_UPGRADE_NOT_APPLICABLE`; `V061`, `61/61`, `80` `FORCE RLS`). Confirmed `recharts@3.11.2` is already installed in `apps/merchant-dashboard/package.json`.
- **Files Added / Updated:**
  - `packages/api-client/src/index.ts`: re-exported `AnalyticsDailyPoint`, `AnalyticsFreshness`, `AnalyticsKpiSummary`, `MerchantAnalyticsResponse`.
  - `apps/merchant-dashboard/src/app/routing/AppRouter.tsx`: excluded `"analytics"` from placeholders and mounted lazy `/analytics`.
  - `apps/merchant-dashboard/src/features/analytics/api/analytics-api.ts`: typed `getMerchantAnalytics` adapter using `URLSearchParams` over `MerchantApiClient`.
  - `apps/merchant-dashboard/src/features/analytics/analytics-format.ts`: timezone-aware `getTodayInTimezone` (`Asia/Kolkata` default / `UTC`), pure Gregorian `shiftIsoDate`/`countInclusiveDays`, presets (`TODAY`, `LAST_7_DAYS`, `LAST_30_DAYS`, `CURRENT_MONTH`, `CUSTOM`), max-`93`-day & inverted-range validation, negative-safe `formatAnalyticsMoney` (integer paise), `formatFreshnessTimestamp`, and exact `DailyMetricAggregationPolicy.java` KPI definitions.
  - `apps/merchant-dashboard/src/features/analytics/components/AnalyticsFilters.tsx` & `AnalyticsKpiGrid.tsx`: four authoritative KPI cards (**Net sales**, **Gross sales**, **Eligible orders**, **Average order value**) with zero fabricated growth arrows + 12-tile **Financial & settlement breakdown** derived from the single authoritative response.
  - `apps/merchant-dashboard/src/features/analytics/pages/AnalyticsPage.tsx`: tenant-scoped query key, `Rollup up to date` / dirty-bucket freshness indicator, explicit `Analytics unavailable` error state (never placeholder `₹0.00`) distinct from genuine empty windows, and `/exports` navigation link when authorized.
  - `apps/merchant-dashboard/src/__tests__/analytics-workspace-9f1.test.tsx` (`5/5`), extended `apps/merchant-dashboard/e2e/orders-e2e-helpers.mjs` (optional `withWorker` headless `worker` profile JVM + `commerceos-exports` MinIO bucket), and `apps/merchant-dashboard/e2e/verify-9f1.mjs`.
- **Consolidated Verification (After Final Edit):**
  - `pnpm format:check`: Passed.
  - `pnpm -r peers check`: Passed.
  - `pnpm typecheck`: `6/6` projects passed.
  - `pnpm lint`: `0` errors / `0` warnings.
  - `pnpm -r --workspace-concurrency=1 test`: **`386/386` across `87` files** (`api-client 8/1`, `ui 5/1`, `validation 7/1`, `merchant-dashboard 128/29`, `platform-admin 1/1`, `storefront 237/54`).
  - `pnpm build`: **`6/6` builds passed** (`AnalyticsPage-D0up1cOG.js 12.78 kB / 4.79 kB gzip`, `index-zgzLePTF.js 600.55 kB / 183.38 kB gzip`).
  - `pnpm audit --audit-level=high`: Exit `0` (`2 vulnerabilities found` — `1 low | 1 moderate`, zero high/critical).
  - `pnpm openapi:check`: Passed (`OpenApiContractSyncTest 1/1`, zero drift).
  - `git diff --check`: Clean.
- **Live Disposable Acceptance (`apps/merchant-dashboard/e2e/verify-9f1.mjs` -> `LIVE_9F1_ANALYTICS_WORKSPACE_OK`, `docs/evidence/phase-9f/9f1-analytics-verification.json`):**
  - Real headless `worker` JVM consumed live outbox events into `commerce_events` and rolled up `daily_metrics` for `1` captured prepaid order + `1` confirmed uncollected COD order + `1` pending-payment order (excluded).
  - Verified `eligible: 2` (`prepaid: 1`, `cod: 1`), `gross: 676700`, `net: 659800`, `captured: 335900`, `codCollected: 0`, UTC/IST filter switch, empty `2025-01-01..2025-01-07` window (`0` / `No daily metrics for this period`), client-side inverted-range block, RBAC (`finance: 200`, `manager: 403`, `fulfilment: 403`, `catalog: 403`), Loomcraft cross-tenant isolation (`0` eligible, Kitroom `X-Tenant-Id` IDOR `403`), **`2/2` five-tag `axe-core` states (`0` violations)**, **`8/8` widths (`320..1920`) `0` overflow**, `webStorageLength: 0`, `0` console/page errors, visually inspected all `4` `docs/evidence/phase-9f/9f1-*.png` screenshots, and persistent Compose PG untouched (`commerceEvents: 0`, `dailyMetrics: 0`, `watermarks: 0`, `exportJobs: 0`, `V061`, `61/61`, `80` `FORCE RLS`, `orders=0`).

### Acceptance Criteria F01–F26

| Acceptance ID | Outcome | Evidence |
|---|---|---|
| F01–F09 | PASS | Lazy `/analytics` behind `RequireRoutePermission`, single `GET /merchant/analytics` request, 4 authoritative KPI cards (`Net sales`, `Gross sales`, `Eligible orders`, `Average order value`), exact integer-paise INR formatting (incl. negative net sales), backend-matching definitions. |
| F10–F17 | PASS | Real worker aggregation excluded pending-payment (`eligible=2`), `codCollected=0`, presets & custom range validated (`<=93` days, `startDate<=endDate`), `Asia/Kolkata` & `UTC` midnight-boundary unit tests (`2026-12-31T19:00:00Z`) and live switch verified. |
| F18–F26 | PASS | Empty window (`2025-01-01..2025-01-07`) distinct from `Analytics unavailable` `503` error state, `5`-role RBAC (`finance=200`, `manager`/`fulfilment`/`catalog=403`), Loomcraft isolation + IDOR `403`, `2/2` 5-tag `axe-core` `0` violations, `8/8` widths `0` overflow, persistent DB unchanged. |

- **Status:** **9F.1 complete locally; ready for commit, push & remote CI (`5/5`). `9F.2` not started.**
