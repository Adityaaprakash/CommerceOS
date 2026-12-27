# CommerceOS — Phase 9G Recovery Record

Last updated: 2026-12-27T11:06:00+05:30

## Current State

- **Active checkpoint:** `9G.1` (`IMPLEMENTED_VERIFICATION_PENDING` -> finishing remaining gates, commit, push, CI)
- **Last verified commit / `origin/main`:** `10443b8120463ad5be1f575cd27d1ba832c0aec1` (Phase `9F.6` closure, CI `51951759489` `5/5`)
- **Docker:** Linux Engine `29.9.3`; `commerceos-postgres` (`5432`), `commerceos-redis` (`6379`), `commerceos-minio` (`9000/9001`) all healthy
- **Changed tracked files:** `.ai/CURRENT_STATE.md`, `.ai/PHASE_9F_REPORT.md`, `apps/merchant-dashboard/src/app/routing/AppRouter.tsx`, `packages/api-client/src/index.ts`
- **Untracked 9G.1 files:** `.ai/PHASE_9G_REPORT.md`, `apps/merchant-dashboard/e2e/verify-9g1.mjs`, `apps/merchant-dashboard/src/__tests__/merchant-settings-tax-9g1.test.tsx`, `apps/merchant-dashboard/src/features/settings/**`, `docs/evidence/phase-9g/9g1-*`

## Completed Gates (Reused — Zero Redundant Reruns)

- `prettier --write` + `pnpm format:check`: PASS (`task-9873.log`)
- `pnpm typecheck`: PASS (`6/6`, `task-9873.log`)
- `pnpm lint`: PASS (`0` errors / `0` warnings, `task-9873.log`)
- `pnpm -r --workspace-concurrency=1 test`: PASS (**`407/407`** across **`92`** files: `api-client 8/1`, `ui 5/1`, `validation 7/1`, `merchant-dashboard 149/34`, `platform-admin 1/1`, `storefront 237/54`, `task-9873.log`)
- Live acceptance `verify-9g1.mjs`: PASS (`LIVE_9G1_MERCHANT_SETTINGS_AND_TAX_OK`, `docs/evidence/phase-9g/9g1-verification.json`, `5/5` 5-tag axe `0`, `8/8` widths `0` overflow, persistent PG unchanged)
- Visual QA: Inspected `9g1-store-settings-{desktop,mobile}.png`, `9g1-tax-rules-{desktop,mobile,populated-desktop}.png`

## Remaining Steps

1. **9G.1:** Run `pnpm -r peers check`, `pnpm build`, `pnpm audit --audit-level=high`, `pnpm openapi:check`, `git diff --check`; commit `feat(merchant): implement phase 9g1 merchant settings and tax configuration`; push `origin/main`; verify `5/5` remote CI.
2. **9G.2:** Audit `MerchantPaymentDtos` / `MerchantPaymentConnectionService` / `MerchantPaymentIntegrationController`, implement `/payments`, unit tests, `verify-9g2.mjs` (`LIVE_9G2_PAYMENT_INTEGRATIONS_SECURITY_OK`), visual QA, gates, commit, push, `5/5` remote CI.
3. **9G.3:** Audit `ShippingZoneDtos` / `ShippingZoneService` / `MerchantShippingDtos` / `MerchantShippingConnectionService`, implement `/shipping` (incl. `shippingTaxRuleId` & `cod_rules.taxRuleId` linkage), unit tests, `verify-9g3.mjs` (`LIVE_9G3_SHIPPING_CONFIGURATION_AND_INTEGRATION_OK`), visual QA, gates, commit, push, `5/5` remote CI.

## External Open Gates (Preserved)

- `G80 MANUAL_NVDA_PENDING`, `REAL_RAZORPAY_TEST_VERIFICATION_PENDING`, `REAL_SHIPROCKET_VERIFICATION_PENDING`, `REAL_NOTIFICATION_SENDER_VERIFICATION_PENDING`, `MAIN_PROTECTED=False`, `R-02`–`R-05`, `R-07`, CA/GST & DPDP reviews, prod KMS/S3/email infra, field Core Web Vitals, Razorpay iframe a11y, guest lost-response recovery, Phase `10D`/`10E` entitlements, `1 low | 1 moderate` npm advisories.
