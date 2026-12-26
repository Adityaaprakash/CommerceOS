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

- **Status:** **9F.1 Complete & CI-Verified (`5da1e45` / CI `51920801009` `5/5` Passed).**

---

## 9F.2 — Recharts Trends, Metric Definitions & Accessible HTML Table Alternatives

- **Scope:** Added lazy-isolated `recharts@3.11.2` single-scale daily trend visualization, keyboard-operable **Chart / Table** toggle with semantic HTML `<table>` parity, and verbatim Phase 7E metric definitions to `/analytics` with **zero backend Java or Flyway changes** (`DATABASE_UPGRADE_NOT_APPLICABLE`; `V061`, `61/61`, `80` `FORCE RLS`).
- **Files Added / Updated:**
  - `apps/merchant-dashboard/src/features/analytics/analytics-format.ts`: added `TrendSeriesKey`, `TrendSeriesOption`, and `TREND_SERIES_OPTIONS` (extracted cleanly for React Fast Refresh ESLint compliance).
  - `apps/merchant-dashboard/src/features/analytics/components/AnalyticsTrendChart.tsx`: single-scale `BarChart` (`isAnimationActive={false}` reduced-motion safe, exact integer-paise Y-axis & tooltip formatting, `ReferenceLine y={0}` for negative net sales days, zero fabricated missing days, accessible `role="img"` summary label).
  - `apps/merchant-dashboard/src/features/analytics/components/AnalyticsTrendTable.tsx`: semantic `<table>` (`<caption>`, `<th scope="col">`, `<th scope="row">`, right-aligned `tabular-nums`, exact row-by-row parity with `dailyTrend`).
  - `apps/merchant-dashboard/src/features/analytics/components/AnalyticsTrendsSection.tsx` & `AnalyticsMetricDefinitions.tsx`: keyboard-operable `Chart` / `Table` toggle, series selector (`Net sales`, `Gross sales`, `Eligible orders`, `Product refunds`, `Prepaid captured`, `COD collected`), expandable `<details>` metric definitions with verbatim backend formula and non-legal-advice notice.
  - `apps/merchant-dashboard/src/features/analytics/pages/AnalyticsPage.tsx`: integrated `<AnalyticsTrendsSection />` and `<AnalyticsMetricDefinitions />`.
  - `apps/merchant-dashboard/src/__tests__/analytics-trends-9f2.test.tsx` (`2/2`), updated `analytics-workspace-9f1.test.tsx` (`ResponsiveContainer` stub + `5000ms` cold lazy-chunk timeout), and `apps/merchant-dashboard/e2e/verify-9f2.mjs`.
- **Consolidated Verification (After Final Edit):**
  - `pnpm format:check`: Passed.
  - `pnpm -r peers check`: Passed.
  - `pnpm typecheck`: `6/6` projects passed.
  - `pnpm lint`: `0` errors / `0` warnings.
  - `pnpm -r --workspace-concurrency=1 test`: **`388/388` across `88` files** (`api-client 8/1`, `ui 5/1`, `validation 7/1`, `merchant-dashboard 130/30`, `platform-admin 1/1`, `storefront 237/54`).
  - `pnpm build`: **`6/6` builds passed** (`index-RA1K5o9q.js 600.78 kB / 183.44 kB gzip` — Recharts isolated inside lazy `AnalyticsPage-oZB9EZ8R.js 442.14 kB / 126.26 kB gzip`).
  - `pnpm audit --audit-level=high`: Exit `0` (`2 vulnerabilities found` — `1 low | 1 moderate`, zero high/critical).
  - `pnpm openapi:check`: Passed (`OpenApiContractSyncTest 1/1`, zero drift).
  - `git diff --check`: Clean.
- **Live Disposable Acceptance (`apps/merchant-dashboard/e2e/verify-9f2.mjs` -> `LIVE_9F2_ANALYTICS_TRENDS_ACCESSIBILITY_OK`, `docs/evidence/phase-9f/9f2-trends-verification.json`):**
  - Real headless `worker` JVM aggregated coupon-discounted prepaid capture (`₹200.00` off) + `₹1,000.00` partial refund (`recognizedProductRefundPaise: 98101` ex-shipping prorated!) + COD order + pending-payment order (excluded): `eligibleOrderCount: 2`, `discountsPaise: 20000`, `grossSalesPaise: 656700`, `successfulRefundPaise: 100000`, `netSalesPaise: 541699`.
  - Verified Chart ↔ Table row parity (`1 === 1`), verbatim formula displayed, **`3/3` five-tag `axe-core` states (`0` violations)** (`analytics-trend-chart-1440`, `analytics-trend-table-1440`, `analytics-definitions-1440`), **`8/8` widths (`320..1920`) `0` overflow**, `webStorageLength: 0`, `0` console/page errors, visually inspected `9f2-*.png` captures (note: `9f2-metric-definitions.png` scrolled back to top after `axe`, full expanded definitions visible in `9f2-sales-trend.png`/`9f2-analytics-table.png`/`9f2-analytics-mobile.png`), and persistent Compose PG untouched.

### Acceptance Criteria F27–F54

| Acceptance ID | Outcome | Evidence |
|---|---|---|
| F27–F34 | PASS | Already-installed `recharts@3.11.2` lazy-isolated (`AnalyticsPage-oZB9EZ8R.js`), single-scale monetary & count series, exact INR ticks/tooltips, UTC/IST day labels, responsive zero-overflow chart. |
| F35–F42 | PASS | Keyboard-operable `Chart`/`Table` toggle, semantic HTML `<table>` parity (`1=1`), accessible legend/summary, verbatim metric definitions, empty trend state without fake points, missing days omitted, reduced-motion safe (`isAnimationActive={false}`). |
| F43–F54 | PASS | Discounted (`20000`) + partial refund (`98101` product / `100000` gross) + pending excluded (`eligible=2`), `netSales=541699`, `3/3` 5-tag `axe-core` `0` violations, `8/8` widths `0` overflow, persistent PG unchanged (`commerceEvents=0`, `dailyMetrics=0`, `exportJobs=0`). |

- **Status:** **9F.2 Complete & CI-Verified (`45e6a7f` / CI `51924067157` `5/5` Passed).**

---

## 9F.3 — Asynchronous Export Workspace, `SALES`/`INVENTORY`/`TAX` Creation, Job History & Bounded Polling

- **Scope:** Replaced the `/exports` placeholder with lazy `ExportsPage` (`/exports`) behind `RequireRoutePermission routeId="exports"` (`FINANCE_EXPORT`), directly consuming `POST /api/v1/merchant/exports`, `GET /api/v1/merchant/exports`, and `GET /api/v1/merchant/exports/{exportId}` via generated `@commerceos/api-client` DTOs with **zero backend Java or Flyway changes** (`DATABASE_UPGRADE_NOT_APPLICABLE`; `V061`, `61/61`, `80` `FORCE RLS`). Preserved `GET /api/v1/merchant/exports/{exportId}/download` strictly for `9F.4` (UI displays `"Artifact ready (9F.4 download)"` with no non-functional Download button).
- **Files Added / Updated:**
  - `packages/api-client/src/index.ts`: re-exported `CreateMerchantExportRequest`, `MerchantExportFiltersView`, `MerchantExportJobResponse`, `MerchantExportPageResponse`.
  - `apps/merchant-dashboard/src/app/routing/AppRouter.tsx`: excluded `"exports"` from placeholders and mounted lazy `/exports`.
  - `apps/merchant-dashboard/src/features/exports/api/exports-api.ts`: typed `listExportJobs`, `getExportJob`, and `createExportJob` (`includeTenantHeader: true`, explicit `Idempotency-Key`).
  - `apps/merchant-dashboard/src/features/exports/exports-format.ts`: `EXPORT_POLL_INTERVAL_MS = 3_000`, `EXPORT_MAX_ROWS_LIMIT = 50_000`, `EXPORT_MAX_BYTES_LIMIT = 20 MiB`, `24h` artifact / `5m` signed URL TTL constants, `SALES` (`38` cols) / `INVENTORY` (`18` cols) / `TAX` (`36` cols) options, 6 lifecycle status metas, `hasNonTerminalExportJobs`, `formatExportBytes`, `formatExportFilterSummary`, `createExportIdempotencyKey`, and `isUncertainExportFailure`.
  - `apps/merchant-dashboard/src/features/exports/components/ExportStatusBadge.tsx`: semantic lifecycle status badge.
  - `apps/merchant-dashboard/src/features/exports/components/ExportRequestDialog.tsx`: mutually exclusive `SALES`/`TAX` date-range vs `INVENTORY` snapshot forms (`locationId` dropdown gated behind inventory permissions + UUID fallback & `lowStockOnly`), reactive `MFA_STEP_UP_REQUIRED` replay via `useStepUp({ requiredPermission: "FINANCE_EXPORT", forceFresh: true })` preserving the exact `Idempotency-Key`, duplicate-submit `inFlight` ref, uncertain-outcome lock, and workspace fencing.
  - `apps/merchant-dashboard/src/features/exports/components/ExportJobDetailDialog.tsx`: single-job detail view polling non-terminal jobs every `3s` and stopping at terminal state/error while hiding internal object keys and claim tokens.
  - `apps/merchant-dashboard/src/features/exports/pages/ExportsPage.tsx`: type/status/pageSize filters, HMAC keyset cursor reset on filter changes, bounded `3s` `refetchInterval` stopping on terminal states/error/unmount/workspace switch, and honest ready-state labeling (`9F.4` download deferred).
  - `apps/merchant-dashboard/src/__tests__/export-jobs-9f3.test.tsx` (`3/3`), `apps/merchant-dashboard/e2e/verify-9f3.mjs`, and cold-import contention stabilization in `analytics-workspace-9f1.test.tsx` (lightweight zero-import `recharts` mock), `analytics-trends-9f2.test.tsx` (real Recharts preserved with `15000ms` `findByRole` / `30000ms` test timeout), and `refund-credit-notes-9e4.test.tsx` (`5000ms` `findByRole`).
- **Consolidated Verification (After Final Edit):**
  - `pnpm format:check`: Passed.
  - `pnpm -r peers check`: Passed.
  - `pnpm typecheck`: `6/6` projects passed.
  - `pnpm lint`: `0` errors / `0` warnings.
  - `pnpm -r --workspace-concurrency=1 test`: **`391/391` across `89` files** (`api-client 8/1`, `ui 5/1`, `validation 7/1`, `merchant-dashboard 133/31`, `platform-admin 1/1`, `storefront 237/54`).
  - `pnpm build`: **`6/6` builds passed** (`ExportsPage-CetlX1_3.js 19.87 kB / 6.94 kB gzip`, `AnalyticsPage-CwbBM8q7.js 437.42 kB / 124.90 kB gzip`, `index-pk_RLTw7.js 601.31 kB / 183.55 kB gzip`, `index-DTl17GBq.css 43.72 kB / 8.80 kB gzip`).
  - `pnpm audit --audit-level=high`: Exit `0` (`2 vulnerabilities found` — `1 low | 1 moderate`, zero high/critical).
  - `pnpm openapi:check`: Passed (`OpenApiContractSyncTest 1/1`, zero drift).
  - `git diff --check`: Clean.
- **Live Disposable Acceptance (`apps/merchant-dashboard/e2e/verify-9f3.mjs` -> `LIVE_9F3_ASYNC_EXPORT_JOBS_OK`, `docs/evidence/phase-9f/9f3-exports-verification.json`):**
  - Verified `403 MFA_STEP_UP_REQUIRED` blocked direct `POST /merchant/exports`, cancelling TOTP step-up created `0` jobs, and completing TOTP step-up queued `SALES` (`202 Accepted`).
  - Real headless `worker` JVM generated all `3` formula-safe CSV artifacts in private MinIO `commerceos-exports` (`jobsCount: 3`, `columnCounts: { SALES: 38, INVENTORY: 18, TAX: 36 }`, `taxHasNegativeCreditNote: true`, anonymous bucket access rejected `403` `privateAnonBlocked: true`), and bounded UI polling stopped cleanly at `READY`.
  - Verified RBAC (`manager: 403`, `catalog: 403`), cross-tenant job IDOR (`404`), cross-tenant `X-Tenant-Id` header override (`403`), **`3/3` five-tag `axe-core` states (`0` violations)** (`exports-empty-1440`, `export-request-dialog-1440`, `exports-ready-1440`), **`8/8` widths (`320..1920`) `0` overflow**, `webStorageLength: 0`, visually inspected all `5` `docs/evidence/phase-9f/9f3-*.png` captures, and persistent Compose PG untouched (`exportJobs: 0`, `commerceEvents: 0`, `dailyMetrics: 0`, `watermarks: 0`, `V061`, `61/61`, `80` `FORCE RLS`, `orders=0`, `stockRows=13`, `onHand=135`, `audit=83`).

### Acceptance Criteria F55–F95 & Golden Journeys F–H

| Acceptance ID | Outcome | Evidence |
|---|---|---|
| F55–F67 | PASS | Lazy `/exports`, mutually exclusive `SALES`/`TAX` date-range & `INVENTORY` snapshot request dialog, `locationId` permission gating + UUID fallback, `lowStockOnly`, exact `Idempotency-Key` preservation across fresh TOTP step-up replay, cancelled MFA creates `0` jobs, uncertain-outcome lock. |
| F68–F80 | PASS | Real worker CSV generation into private MinIO `commerceos-exports` (`SALES=38`, `INVENTORY=18`, `TAX=36`), negative credit note preserved in `TAX`, anonymous bucket `403`, honest ready-state labeling (`9F.4` download deferred), HMAC cursor reset on filters, internal object keys/tokens hidden. |
| F81–F95 | PASS | Bounded `3s` polling stops cleanly at terminal states/error/unmount/workspace switch, `manager`/`catalog` `403`, cross-tenant job `404` & header `403`, `3/3` 5-tag `axe-core` `0` violations, `8/8` widths `0` overflow, `webStorageLength: 0`, persistent PG unchanged. |

- **Status:** **9F.3 Complete & CI-Verified (`fc59471` / CI `51928234910` `5/5` Passed).**

---

## 9F.4 — Secure Export Downloads, Download-Specific Step-Up MFA & Artifact Expiry Handling

- **Scope:** Replaced the `9F.3` placeholder copy on `/exports` and `ExportJobDetailDialog` with real authorized CSV download flows consuming `GET /api/v1/merchant/exports/{exportId}/download` (`FINANCE_EXPORT` + fresh session-bound step-up MFA, zero ₹5,000 threshold, `Cache-Control: no-store`, signed URL TTL capped `<= artifactExpiresAt`) with **zero backend Java or Flyway changes** (`DATABASE_UPGRADE_NOT_APPLICABLE`; `V061`, `61/61`, `80` `FORCE RLS`).
- **Files Added / Updated:**
  - `packages/api-client/src/index.ts`: re-exported `MerchantExportDownloadResponse`.
  - `apps/merchant-dashboard/src/features/exports/api/exports-api.ts`: added `getExportDownload(apiClient, exportId, signal)` (`includeTenantHeader: true`).
  - `apps/merchant-dashboard/src/features/exports/exports-format.ts`: added `isExportArtifactDownloadable`, `isExportArtifactUnavailableError`, `getSafeExportDownloadHref` (rejects embedded credentials, whitespace/control chars via ESLint-safe char-code checks, non-HTTPS outside loopback dev/E2E origins, and dangerous schemes), `sanitizeExportDownloadFileName`, and `triggerSecureAttachmentDownload` (ephemeral `<a>` with `rel="noopener noreferrer"`, `referrerpolicy="no-referrer"`, immediately removed in `finally`).
  - `apps/merchant-dashboard/src/features/exports/useExportDownload.ts`: reusable hook with per-job `downloadingIds` (`Set` — never locks unrelated rows), duplicate-click `inFlightIds`, tenant-scoped `feedback` (prevents stale cross-workspace notices), reactive `MFA_STEP_UP_REQUIRED` TOTP replay via `useStepUp({ requiredPermission: "FINANCE_EXPORT", forceFresh: true })`, workspace/session/permission revalidation before and after MFA, no auto-retry loop on uncertain failures, authoritative refresh on `409`/`404`/`403`/`MEDIA_STORAGE_UNAVAILABLE`, and honest `"Download initiated"` copy noting signed bearer links cannot be revoked early.
  - `apps/merchant-dashboard/src/features/exports/pages/ExportsPage.tsx`, `ExportJobDetailDialog.tsx`, and `ExportRequestDialog.tsx`: replaced `"Artifact ready (9F.4 download)"` with actionable per-row & detail-dialog **Download CSV** buttons gated on `status === "READY" && artifactAvailable === true && expiresAt > now`; clear `Expired (no download)` / `Artifact unavailable` states; removed deferred `9F.4` copy.
  - `apps/merchant-dashboard/src/__tests__/export-download-security-9f4.test.tsx` (`5/5`), cold-load `findByText` timeout stabilization in `coupons-promotions-9e5.test.tsx`, and `apps/merchant-dashboard/e2e/verify-9f4.mjs`.
- **Live Disposable Acceptance (`apps/merchant-dashboard/e2e/verify-9f4.mjs` -> `LIVE_9F4_SECURE_EXPORT_DOWNLOADS_OK`, `docs/evidence/phase-9f/9f4-downloads-verification.json`):**
  - Real browser downloads via UI (`Download CSV` on `/exports` row & inside `ExportJobDetailDialog`): `SALES` (`38` cols), `INVENTORY` (`18` cols), `TAX` (`36` cols); valid RFC 4180 parsing; synthetic malicious formula fixtures neutralized (`neutralizedProduct: true` `'=HYPERLINK(...)`, `neutralizedLocation: true` `'@SUM(...)`); un-prefixed signed negative numeric `CREDIT_NOTE` preserved (`taxNegativeCreditNote: true`).
  - Security & lifecycle: direct `GET /download` rejected `403 MFA_STEP_UP_REQUIRED` when MFA expired; cancelled TOTP triggered zero downloads; real TOTP authorized download; fresh MFA window reused without redundant prompt; anonymous MinIO GET returned `403`; signed TTL observed `300s` (`<= artifactExpiresAt`); simulated expiry returned `409` and removed UI button; simulated cleanup (`status='EXPIRED'`, `object_key=NULL`, `artifact_cleanup_status='CLEANED'`, `artifact_cleaned_at=now()`) returned `409`; `auditEventsCount: 11` with zero signed URL/signature/CSV leaked.
  - Full RBAC & isolation: `owner: 200`, `managerWithFinanceExport: 200`, `restrictedTenant: 200`, `suspendedTenant: 403`, `manager: 403`, `catalog: 403`, `fulfilment: 403`, `revoked: 403` (mid-session revocation); `crossJobStatus: 404`, `crossDownloadStatus: 404`, `forgedTenantStatus: 403`.
  - Accessibility & visual QA: **`4/4` five-tag `axe-core` states (`0` violations)** (`exports-ready-download-1440`, `export-download-mfa-1440`, `export-detail-expiry-1440`, `export-expired-1440`), **`8/8` widths (`320..1920`) `0` overflow**, `webStorageLength: 0`, visually inspected all `5` `docs/evidence/phase-9f/9f4-*.png` captures (no TOTP secrets/QR codes/signed URLs visible), persistent Compose PG unchanged.

### Acceptance Criteria F96–F125 & Golden Journeys I–J

| Acceptance ID | Outcome | Evidence |
|---|---|---|
| F96–F105 | PASS | `GET /merchant/exports/{id}/download` typed integration, `Download CSV` on list & detail dialog, per-row loading (unrelated rows unlocked), `getSafeExportDownloadHref` URL/scheme/credential checks, ephemeral `<a>` with `noopener noreferrer` + `referrerpolicy="no-referrer"`, zero Web Storage persistence. |
| F106–F115 | PASS | Download-specific `MFA_STEP_UP_REQUIRED` TOTP challenge, cancel creates `0` downloads, fresh backend window reuse, real browser RFC 4180 downloads (`SALES=38`, `INVENTORY=18`, `TAX=36`), formula neutralization (`'=HYPERLINK`, `'@SUM`), negative `CREDIT_NOTE` preserved, anonymous MinIO `403`, `signedTtl=300s`. |
| F116–F125 (Journeys I & J) | PASS | Journey I (authorized secure download) & Journey J (unauthorized/expired/cleaned/cross-tenant denial): `8`-case RBAC/tenant-status matrix (`owner`/`mgrExtra`/`restricted=200`, `suspended`/`manager`/`catalog`/`fulfilment`/`revoked=403`), cross-tenant `404`/`404`/`403`, expired & cleaned `409`, `11` clean audit rows, `4/4` 5-tag `axe-core` `0`, `8/8` widths `0` overflow. |

- **Consolidated Verification (After Final Edit):**
  - `pnpm format:check`: Passed.
  - `pnpm -r peers check`: Passed.
  - `pnpm typecheck`: `6/6` projects passed.
  - `pnpm lint`: `0` errors / `0` warnings.
  - `pnpm -r --workspace-concurrency=1 test`: **`396/396` across `90` files** (`api-client 8/1`, `ui 5/1`, `validation 7/1`, `merchant-dashboard 138/32`, `platform-admin 1/1`, `storefront 237/54`).
  - `pnpm build`: **`6/6` builds passed** (`ExportsPage-Dgn1td-R.js 26.88 kB / 8.92 kB gzip`, `AnalyticsPage-Ba45qMEB.js 437.42 kB / 124.90 kB gzip`, `index-BsxSba02.js 601.31 kB / 183.57 kB gzip`, `index-DTl17GBq.css 43.72 kB / 8.80 kB gzip`).
  - `pnpm audit --audit-level=high`: Exit `0` (`2 vulnerabilities found` — `1 low | 1 moderate`, zero high/critical).
  - `pnpm openapi:check`: Passed (`OpenApiContractSyncTest 1/1`, zero drift).
  - `git diff --check`: Clean.
- **Status:** **9F.4 Complete & CI-Verified (`f990632` / CI `51933783288` `5/5` Passed).**

---

## 9F.5 — Reporting Reconciliation, Contextual Export UX, Accessibility & Performance Refinement

- **Scope:** Added contextual **Analytics → `Export SALES CSV`** handoff (reusing `ExportRequestDialog` with optional pre-populated validated period/timezone props and zero auto-submission), performed 8-way live financial reconciliation across backend API, KPI cards, 12-tile breakdown, chart, HTML table, and all three CSV export artifacts, audited polling/privacy/sticky-header focus/reduced-motion accessibility, and verified production bundle isolation with **zero backend Java or Flyway changes** (`DATABASE_UPGRADE_NOT_APPLICABLE`; `V061`, `61/61`, `80` `FORCE RLS`).
- **Files Added / Updated:**
  - `apps/merchant-dashboard/src/features/exports/components/ExportRequestDialog.tsx`: added optional `initialType`, `initialStartDate`, `initialEndDate`, and `initialTimezone` props (preserving single export workflow, `MFA_STEP_UP_REQUIRED` handling, and `Idempotency-Key`).
  - `apps/merchant-dashboard/src/features/analytics/pages/AnalyticsPage.tsx`: added **Export SALES CSV** button (when `canExport && data`) opening reused `ExportRequestDialog` pre-populated with validated `appliedRange` and `timezone`, plus tenant-scoped `"Export job queued"` banner with `<Link to="/exports">Open Exports</Link>` clearly distinguishing async queueing from completed downloads.
  - `apps/merchant-dashboard/src/__tests__/reporting-reconciliation-9f5.test.tsx` (`1/1`) and `apps/merchant-dashboard/e2e/verify-9f5.mjs`.
- **Bundle & Performance Comparison (vs `9F.3` Baseline):**
  - `index.js`: `601.31 kB / 183.55 kB gzip` → **`601.32 kB / 183.56 kB gzip`** (`+0.01 kB`, Recharts completely outside entry bundle).
  - Lazy `AnalyticsPage`: `437.42 kB / 124.90 kB gzip` → **`439.03 kB / 125.35 kB gzip`** (`+1.61 kB`).
  - Shared lazy `ExportRequestDialog`: **`15.12 kB / 6.04 kB gzip`** (deduplicated between `AnalyticsPage` and `ExportsPage`).
  - Lazy `ExportsPage`: `19.87 kB / 6.94 kB gzip` → **`17.18 kB / 5.72 kB gzip`** (smaller after dialog extraction).
- **Live Disposable Acceptance (`apps/merchant-dashboard/e2e/verify-9f5.mjs` -> `LIVE_9F5_REPORTING_RECONCILIATION_OK`, `docs/evidence/phase-9f/9f5-reconciliation-verification.json`):**
  - Integrated dataset (`1` coupon-discounted `₹200` off prepaid order + dispatch invoice + `₹500` partial refund + credit note, `1` confirmed COD order `₹0` collected, `1` pending-payment order excluded, `1` `is_test=true` order excluded):
    - `eligibleOrderCount: 2`, `discountsPaise: 20000`, `grossSalesPaise: 656700`, `capturedPaymentPaise: 315900`, `codCollectedPaise: 0`, `recognizedProductRefundPaise: 49050`, `netSalesPaise: 590750`.
    - `SALES` CSV (`38` cols) exact match vs Analytics API (`salesCsvMatchedApi: true`).
    - `INVENTORY` CSV (`18` cols) `on_hand` sum `121 === dbOnHand: 121`.
    - `TAX` CSV (`36` cols) unique docs `2 === dbInvoiceCount: 2` (`hasNegCredit: true`).
  - Verified contextual **Analytics → Export SALES CSV** preserved `Today` / `Asia/Kolkata` without auto-submitting; `scrollPaddingTop: "76px"` prevents sticky-header focus obscurity (`apps/merchant-dashboard/src/index.css`); `prefers-reduced-motion: reduce` honored; **`5/5` five-tag `axe-core` states (`0` violations)**; **`8/8` widths (`320..1920`) `0` overflow**; Kitroom → Loomcraft workspace switch cleared prior-tenant data (`workspaceSwitchIsolated: true`); `webStorageLength: 0`; visually inspected all `6` `docs/evidence/phase-9f/9f5-*.png` captures; persistent Compose PG untouched.

### Acceptance Criteria F126–F155 & Golden Journeys K–M

| Acceptance ID | Outcome | Evidence |
|---|---|---|
| F126–F137 (Journey K) | PASS | 8-way reconciliation across Analytics API, 4 KPI cards, 12-tile breakdown, chart, HTML table, `SALES` (`38` cols), `INVENTORY` (`18` cols, `121=121`), and `TAX` (`36` cols, `2=2`, negative `CREDIT_NOTE`); pending-payment & `is_test=true` excluded; `netSales=590750` exact. |
| F138–F145 (Journey L) | PASS | Contextual `Export SALES CSV` handoff pre-fills validated period/timezone with zero auto-submit; shared `ExportRequestDialog` chunk; Kitroom → Loomcraft switch isolates analytics (`0`), exports (`No exports requested yet`), and clears tenant-scoped banners. |
| F146–F155 (Journey M) | PASS | `5/5` 5-tag `axe-core` `0` violations, `8/8` widths `0` overflow, `scroll-padding-top: 76px`, Escape focus restoration, `prefers-reduced-motion: reduce`, non-color negative net-sales indicators, `webStorageLength: 0`, Recharts isolated from entry bundle. |

- **Consolidated Verification (After Final Edit):**
  - `pnpm format:check`: Passed.
  - `pnpm -r peers check`: Passed.
  - `pnpm typecheck`: `6/6` projects passed.
  - `pnpm lint`: `0` errors / `0` warnings.
  - `pnpm -r --workspace-concurrency=1 test`: **`397/397` across `91` files** (`api-client 8/1`, `ui 5/1`, `validation 7/1`, `merchant-dashboard 139/33`, `platform-admin 1/1`, `storefront 237/54`).
  - `pnpm build`: **`6/6` builds passed** (`index-K63Ko_Tg.js 601.32 kB / 183.56 kB gzip`, `AnalyticsPage-DKU71fGj.js 439.03 kB / 125.35 kB gzip`, `ExportRequestDialog-C40ZL9BP.js 15.12 kB / 6.04 kB gzip`, `ExportsPage-aWhQi46I.js 17.18 kB / 5.72 kB gzip`, `index-DTl17GBq.css 43.72 kB / 8.80 kB gzip`).
  - `pnpm audit --audit-level=high`: Exit `0` (`2 vulnerabilities found` — `1 low | 1 moderate`, zero high/critical).
  - `pnpm openapi:check`: Passed (`OpenApiContractSyncTest 1/1`, zero drift).
  - `git diff --check`: Clean.
- **Status:** **9F.5 Complete & CI-Verified (`9643ed6` / CI `51937941208` `5/5` Passed).**

---

## 9F.6 — Integrated Acceptance, Targeted Backend Closure, Final Regression & Phase 9F Closure

### Checkpoint Summary Matrix (Phase 9F.1–9F.6)

| Checkpoint | Scope | Commit | Remote CI | Result |
|---|---|---|---|---|
| **9F.1** | Analytics workspace, 4 KPI cards, reporting period & timezone controls | `5da1e453abc5e84660c5fe1f66c1b5a39cb951a4` | `51920801009` | **5/5 passed** |
| **9F.2** | Recharts trends, metric definitions & semantic HTML table parity | `45e6a7f59f1d1fd398c60554b39206a0bdacc18b` | `51924067157` | **5/5 passed** |
| **9F.3** | Async exports workspace, `SALES`/`INVENTORY`/`TAX`, creation MFA & polling | `fc59471b218d6ae505d2db1f858e5c83eae21954` | `51928234910` | **5/5 passed** |
| **9F.4** | Secure CSV downloads, download-specific MFA, URL safety & expiry | `f990632b959c2686179588ec5138a0a547446f16` | `51933783288` | **5/5 passed** |
| **9F.5** | 8-way reconciliation, contextual `Export SALES CSV` UX & a11y/perf | `9643ed6dd8b1895dad5173bff0a3383a9c8ae2e6` | `51937941208` | **5/5 passed** |
| **9F.6** | Integrated closure smoke, 12 targeted backend suites & final regression | Closure commit (see Git log) | Pending exact-SHA CI | Local verified |

### Consolidated Requirement-to-Evidence Matrix

| Capability | Impl Ref | Test / Script | Evidence | Observed Result | Status |
|---|---|---|---|---|---|
| Analytics route & RBAC | `AppRouter.tsx`, `AnalyticsPage.tsx` | `analytics-workspace-9f1.test.tsx`, `verify-9f1.mjs` | `9f1-analytics-verification.json` | `finance: 200`, `manager`/`fulfilment`/`catalog: 403`, Loomcraft `0` / IDOR `403` | `PASS` |
| KPI & reporting periods | `AnalyticsKpiGrid.tsx`, `AnalyticsFilters.tsx` | `analytics-workspace-9f1.test.tsx`, `verify-9f1.mjs` | `9f1-analytics-verification.json` | Single fetch, `eligible=2`, `gross=676700`, `net=659800`, `codCollected=0`, max `93`d | `PASS` |
| UTC/IST correctness | `analytics-format.ts`, Phase 7E backend | `analytics-workspace-9f1.test.tsx`, `verify-9f1.mjs`, `verify-9f6.mjs` | `9f1-*.json`, `9f6-*.json` | Midnight rollover `2026-12-31T19:00:00Z` + live IST/UTC switch | `PASS` |
| Recharts & table parity | `AnalyticsTrendChart.tsx`, `AnalyticsTrendTable.tsx` | `analytics-trends-9f2.test.tsx`, `verify-9f2.mjs`, `verify-9f6.mjs` | `9f2-trends-verification.json`, `9f6-*.json` | Lazy `recharts@3.11.2`, single-scale series, Chart↔Table parity exact, `isAnimationActive={false}` | `PASS` |
| Financial metric definitions | `AnalyticsMetricDefinitions.tsx` | `analytics-trends-9f2.test.tsx`, `verify-9f2.mjs` | `9f2-trends-verification.json` | Verbatim Phase 7E formula, non-statutory GST disclaimer | `PASS` |
| Export request & creation MFA | `ExportRequestDialog.tsx`, `exports-api.ts` | `export-jobs-9f3.test.tsx`, `verify-9f3.mjs`, `verify-9f6.mjs` | `9f3-exports-verification.json`, `9f6-*.json` | `403 MFA_STEP_UP_REQUIRED`, cancel creates `0` jobs, TOTP preserves `Idempotency-Key` | `PASS` |
| Async workers & polling | `ExportsPage.tsx`, `ExportJobDetailDialog.tsx` | `export-jobs-9f3.test.tsx`, `verify-9f3.mjs`, `verify-9f6.mjs` | `9f3-exports-verification.json`, `9f6-*.json` | Real headless `worker` JVM, bounded `3s` polling stops cleanly at `READY` | `PASS` |
| Private generated CSV files | Phase 7E `ExportCsvReportGenerator`, MinIO | `verify-9f3.mjs`, `verify-9f4.mjs`, `verify-9f6.mjs` | `9f3-*.json`, `9f4-*.json`, `9f6-*.json` | `SALES: 38`, `INVENTORY: 18`, `TAX: 36`; anonymous GET `403` | `PASS` |
| Secure download & MFA | `useExportDownload.ts`, `exports-format.ts` | `export-download-security-9f4.test.tsx`, `verify-9f4.mjs`, `verify-9f6.mjs` | `9f4-downloads-verification.json`, `9f6-*.json` | Download-specific TOTP MFA, ephemeral `<a>` (`noopener noreferrer`, `no-referrer`), URL validation | `PASS` |
| Artifact expiry & isolation | `exports-format.ts`, `MerchantExportService` | `verify-9f4.mjs`, `verify-9f6.mjs` | `9f4-downloads-verification.json`, `9f6-*.json` | `signedTtl=300s <= artifactExpiresAt`, expired/cleaned `409`, `8`-case RBAC matrix, `404`/`404`/`403` | `PASS` |
| Formula safety & credit notes | `FormulaSafeCsvSerializer` | `FormulaSafeCsvSerializerUnitTests`, `verify-9f4.mjs` | `9f4-downloads-verification.json` | `'=HYPERLINK(...)` & `'@SUM(...)` neutralized; negative `CREDIT_NOTE` preserved | `PASS` |
| Financial reconciliation | `AnalyticsPage.tsx`, `ExportRequestDialog.tsx` | `reporting-reconciliation-9f5.test.tsx`, `verify-9f5.mjs`, `verify-9f6.mjs` | `9f5-reconciliation-verification.json`, `9f6-*.json` | 8-way parity: `eligible=2`, `discounts=20000`, `gross=656700`, `refund=49050`, `net=590750`, `inv=121`, `tax=2` | `PASS` |
| Privacy, a11y & responsive | Shared shell, `index.css` | `verify-9f1.mjs`–`verify-9f6.mjs` | `9f1`–`9f6` JSON & PNGs | `0` Web Storage, `11` clean audits (no URLs), `scrollPaddingTop=76px`, `0` 5-tag axe violations across all states, `8/8` widths `0` overflow | `PASS` |

### Targeted Backend Closure Verification (Zero Backend Production Changes in Phase 9F)

- `git diff --name-only fe1843c..HEAD -- apps/backend`: **empty** (`DATABASE_UPGRADE_NOT_APPLICABLE`).
- Executed single targeted Maven run across `12` suites (**`107/107` tests passed**, `0` failures, `0` errors, `0` skipped):
  - `PostgresRlsAndContextIsolationIntegrationTest`: `81/81`
  - `ModuleArchitectureTests`: `2/2`
  - `OpenApiContractSyncTest`: `1/1`
  - `CommerceAnalyticsEventIngestionIntegrationTest`: `2/2`
  - `DailyMetricsAggregationAndReconciliationIntegrationTest`: `2/2`
  - `DailyMetricsAggregationUnitTests`: `3/3`
  - `FormulaSafeCsvSerializerUnitTests`: `3/3`
  - `MerchantExportJobAndCsvIntegrationTest`: `2/2`
  - `MerchantExportSecurityDownloadsAndRetentionIntegrationTest`: `2/2`
  - `MerchantAnalyticsApiAndReconciliationIntegrationTest`: `2/2`
  - `RetentionCoordinatorUnitTests`: `3/3`
  - `RetentionWorkersIntegrationTest`: `4/4`

### Final Integrated Smoke (`apps/merchant-dashboard/e2e/verify-9f6.mjs` -> `LIVE_9F6_REPORTING_AND_EXPORTS_CLOSURE_OK`)

- End-to-end single journey (`docs/evidence/phase-9f/9f6-closure-verification.json`): Kitroom multi-workspace `OWNER` MFA enroll → coupon-discounted prepaid order + capture + invoice + `₹500` partial refund + credit note + COD + pending excluded + `is_test=true` excluded → worker rollup (`eligibleOrders: 2`, `netSalesPaise: 590750`) → IST/UTC switch → table parity → contextual `Export SALES CSV` (no auto-submit, expired MFA triggers TOTP) → `INVENTORY` & `TAX` queued → worker `READY`, polling stopped → expired MFA triggers download-specific TOTP → real browser downloads (`SALES: 38`, `INVENTORY: 18` `on_hand=121`, `TAX: 36` w/ negative `CREDIT_NOTE`) → expiry `409` → Loomcraft switch isolation → sign-out redirects `/auth/login` → dedicated Loomcraft-only `OWNER` cross-tenant `404`/`404`/`403` → `CATALOG` `403` → **`4/4` 5-tag `axe-core` `0` violations**, **`8/8` widths `0` overflow**, `webStorageLength: 0`, visually inspected `9f6-closure-analytics.png`, `9f6-closure-exports.png`, `9f6-closure-mobile.png`, persistent Compose PG untouched.

### Known Limitations & Preserved External Launch Gates

- **Signed URL Bearer Limitation:** Already-issued S3 presigned GET URLs (`<= 5 min`, capped by artifact expiry) remain temporary bearer credentials until expiry and cannot necessarily be revoked immediately upon logout, membership revocation, or workspace switching.
- **Non-Statutory Reporting Notice:** Analytics and `TAX` CSV exports provide operational visibility only — not statutory GST filings, accounting, or legal advice.
- **Preserved Open External Gates:** `G80 MANUAL_NVDA_PENDING`, `REAL_RAZORPAY_TEST_VERIFICATION_PENDING`, `REAL_SHIPROCKET_VERIFICATION_PENDING`, `REAL_NOTIFICATION_SENDER_VERIFICATION_PENDING`, `MAIN_PROTECTED=False`, `R-02`–`R-05`, `R-07`, India CA/GST & DPDP statutory reviews, production KMS/S3/email infrastructure, field Core Web Vitals, Razorpay iframe accessibility, guest lost-response recovery, Phase `10D`/`10E` entitlements, and `1 low | 1 moderate` transitive npm advisories.

- **Status:** **PHASE 9F COMPLETE locally (pending final closure commit, push & exact-SHA remote CI `5/5`). Ready for Phase 9G — Merchant Settings, Integrations, Staff and Audit UI (NOT started).**
- **Preserved Open External Gates:** `G80 MANUAL_NVDA_PENDING`, `REAL_RAZORPAY_TEST_VERIFICATION_PENDING`, `REAL_SHIPROCKET_VERIFICATION_PENDING`, `REAL_NOTIFICATION_SENDER_VERIFICATION_PENDING`, `MAIN_PROTECTED=False`, `R-02`–`R-05`, `R-07`, CA/GST & DPDP statutory reviews, production KMS/S3/email adapters, `1 low | 1 moderate` npm advisories, field Core Web Vitals, Razorpay iframe accessibility, guest lost-response recovery, and Phase `10D`/`10E` entitlements.
