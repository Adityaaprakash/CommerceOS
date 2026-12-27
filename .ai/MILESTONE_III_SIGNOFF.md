# CommerceOS — Milestone III Engineering Sign-Off (Customer Storefront & Merchant Dashboard)

Last updated: `2026-12-27` | Status: **ENGINEERING COMPLETE — SUBJECT TO DOCUMENTED EXTERNAL AND MANUAL ACCEPTANCE GATES**

> **Important Scope Boundary:** Automated `axe-core` sweeps (`wcag2a`, `wcag2aa`, `wcag21a`, `wcag21aa`, `wcag22aa`) verify zero detectable rule violations across tested states, **not** full manual WCAG 2.2 AA certification (manual screen-reader testing `G80 MANUAL_NVDA_PENDING` and Razorpay iframe accessibility remain open). All real external provider credentials, statutory reviews, and production cloud infrastructure gates remain explicitly open pending Phase `10P` / `10A`–`10G`.

---

## 1. Milestone III Phase Completion Matrix

### Phase 8 — Customer Storefront (`8A`–`8G`)

| Sub-Phase | Scope | Closure Commit | Remote CI (`5/5`) | Report |
|---|---|---|---|---|
| **8A** (`8A.1–8A.6`) | Next.js `16.4.6` shell, `@commerceos/ui` tokens, HMAC-signed BFF proxy, `Path=/` SSR auth, nonce CSP | `e57adfb` | `50285642241` | [PHASE_8A_REPORT.md](./PHASE_8A_REPORT.md) |
| **8B** (`8B.1–8B.6`) | Homepage, collections, policy pages (`parse5@8.1.1` AST sanitizer), disclosures, MinIO demo assets | `20dbc21` | `50467952205` | [PHASE_8B_REPORT.md](./PHASE_8B_REPORT.md) |
| **8C** (`8C.1–8C.6`) | Catalog discovery (`/products`), faceted filters, sort, debounced search autocomplete, cursor paging | `0d49562` | `50502339825` | [PHASE_8C_REPORT.md](./PHASE_8C_REPORT.md) |
| **8D** (`8D.1–8D.6`) | Domain-neutral PDP, `4:5` gallery, variant matrix, `cm`/`in` size guides, customizations, PIN check | `ef91002` | `50638616079` | [PHASE_8D_REPORT.md](./PHASE_8D_REPORT.md) |
| **8E** (`8E.1–8E.6`) | Cart drawer & `/cart`, guest-first `/checkout`, coupons, quotes, COD & Razorpay lifecycle, confirmation | `3ba6955` | `50837337390` | [PHASE_8E_REPORT.md](./PHASE_8E_REPORT.md) |
| **8F** (`8F.1–8F.6`) | Shopper auth, cart merge, `/account/**`, invoices, HMAC guest OTP `/track`, returns, ClamAV evidence, DPDP, Tomcat `11.0.29` pin | `1b52526` | `51088551568` | [PHASE_8F_REPORT.md](./PHASE_8F_REPORT.md) |
| **8G** (`8G.1–8G.6`) | SEO canonicals, sitemap/robots, JSON-LD/OG, axe remediation, keyboard/reflow UX, perf cache/LCP, closure | `9120c24` | `51298723818` | [PHASE_8_REPORT.md](./PHASE_8_REPORT.md) |

### Phase 9 — Merchant Dashboard (`9A`–`9G`)

| Sub-Phase | Scope | Closure Commit | Remote CI (`5/5`) | Report |
|---|---|---|---|---|
| **9A** (`9A.1–9A.6`) | Vite shell, generated API client, CSRF/epoch auth, workspace isolation, RBAC, offline MFA & step-up | `ca308c1` | `51350378127` | [PHASE_9A_REPORT.md](./PHASE_9A_REPORT.md) |
| **9B** (`9B.1–9B.6`) | Product list/editor, categories, attributes, variants, add-ons, media upload, collections, size guides, publish | `6d22458` | `51549778385` | [PHASE_9B_REPORT.md](./PHASE_9B_REPORT.md) |
| **9C** (`9C.1–9C.6`) | Inventory balances, immutable movement ledger, adjustments, thresholds, quarantine visibility, RBAC | `a1c8c04` | `51751970418` | [PHASE_9C_REPORT.md](./PHASE_9C_REPORT.md) |
| **9D** (`9D.1–9D.6`) | Orders queue/detail, partial shipments, packing/dispatch, invoices, Shiprocket ops, exceptions/RTO, COD recon | `7fd7fb6` | `51785020035` | [PHASE_9D_REPORT.md](./PHASE_9D_REPORT.md) |
| **9E** (`9E.1–9E.6`) | Customers, DPDP privacy queue, cancellations, returns/QC/exchanges, refunds, credit notes, coupons | `fe1843c` | `51916923548`\* | [PHASE_9E_REPORT.md](./PHASE_9E_REPORT.md) |
| **9F** (`9F.1–9F.6`) | Analytics KPIs, Recharts trends & table parity, async CSV exports, download-specific MFA, expiry & recon | `10443b8` | `51951759489` | [PHASE_9F_REPORT.md](./PHASE_9F_REPORT.md) |
| **9G** (`9G.1–9G.6`) | Settings/GST/tax rules, Razorpay & Shiprocket connections, staff/RBAC, read-only audit API/UI, onboarding & isolated TEST checkout, closure | See Phase 9G Matrix below | See Phase 9G Matrix below | [PHASE_9G_REPORT.md](./PHASE_9G_REPORT.md) |

*\*`9E.6` hit a transient Docker Hub `502` on attempt 1; rerun passed `5/5`.*

### Phase 9G Checkpoint Matrix (`9G.1`–`9G.6`)

| Checkpoint | Commit | Remote CI | Live Marker |
|---|---|---|---|
| **9G.1** (`/settings`, tax rules) | `874f6a9bad39f3c912639898d71e48fb7de9437a` | `52063994001` (`5/5`) | `LIVE_9G1_MERCHANT_SETTINGS_AND_TAX_OK` |
| **9G.2** (`/payments`, Razorpay security) | `c5da2110ee2468840d372a32c28dd30e9cf57474` (supersedes `cfb5e9e`) | `52068145917` (`5/5`) | `LIVE_9G2_PAYMENT_INTEGRATIONS_SECURITY_OK` |
| **9G.3** (`/shipping`, zones & Shiprocket) | `fce8fba123f92f4e53c15d1d0b48c9569de4680a` | `52072194456` (`5/5`) | `LIVE_9G3_SHIPPING_CONFIGURATION_AND_INTEGRATION_OK` |
| **9G.4** (`/staff`, accept, read-only `/audit`) | `eedc2eff76cf233dfb1af4c97a8b8db87256f80c` (supersedes `bafaef2`) | `52081796806` (`5/5`) | `LIVE_9G4_STAFF_RBAC_AND_AUDIT_OK` |
| **9G.5** (`/onboarding`, `is_test` notification suppression, TEST checkout runner) | `129b41bf322b241ddcb6838eed736a5e61bd75fd` | `52089462539` (`5/5`) | `LIVE_9G5_ONBOARDING_AND_TEST_CHECKOUT_OK` |
| **9G.6** (Integrated closure & sign-off) | `e8e85f2e33450ba6cd405239ea36cb6d12c8655b` | `52104797190` (`5/5`) | `LIVE_9G6_MERCHANT_WORKSPACE_CLOSURE_OK` |

---

## 2. Final Engineering Verification Summary

| Gate | Result |
|---|---|
| Backend Maven (`mvnw clean verify`) | **`692/692`** tests across **`130`** Surefire suites (`0` failures, `0` errors, `0` skipped); Spotless clean (`7` format + `902` Java); Checkstyle **`0`** violations; JAR **`102,591,539`** bytes; CycloneDX v1.5 **`184`** components |
| OpenAPI Contract & Client Drift (`pnpm openapi:check`) | **Passed** (`OpenApiContractSyncTest 1/1`, zero drift) |
| Workspace Vitest (`pnpm -r --workspace-concurrency=1 test`) | **`427/427`** across **`96`** test files (`api-client 8/1`, `ui 5/1`, `validation 7/1`, `merchant-dashboard 169/38`, `platform-admin 1/1`, `storefront 237/54`) |
| Workspace TypeScript / ESLint / Prettier / Peers / Build | `prettier --check .` clean, `pnpm -r peers check` clean, `typecheck` **`6/6`**, `eslint .` **`0`** errors/warnings, `build` **`6/6`**, `git diff --check` clean |
| npm Dependency Audit (`pnpm audit --audit-level=high`) | **Passed** (`0` high/critical; `1 low \| 1 moderate` transitive advisories) |
| Integrated Closure E2E (`verify-9g6.mjs`) | **`LIVE_9G6_MERCHANT_WORKSPACE_CLOSURE_OK`** (`analyticsEligibleOrdersExcludingTest: 1`, `6/6` cross-tenant `403`, `logoutStatus: 401`, `webStorageLength: 0`, `secretsLeaked: false`, `8/8` 5-tag axe `0`, `8/8` widths `0` overflow, `persistentDbUnchanged: true`) |
| Minimal Backend Additions in Phase 9G (Zero Flyway Migrations) | `9G.4`: read-only `GET /api/v1/merchant/audit-logs` (`platformops`); `9G.5`: `is_test` notification suppression + `TestPaymentInitiationPort` (`payments`) + `/api/v1/merchant/onboarding/**` (`platformops`) |

---

## 3. Database & Backup Preservation

- **Upgrade Classification:** **`DATABASE_UPGRADE_NOT_APPLICABLE`** (zero Flyway migrations introduced across Phases `8`, `9A`–`9G`).
- **Persistent Compose PostgreSQL State:** Flyway **`V061`**, **`61`** successful migrations, **`0`** failed migrations, **`80`** `FORCE RLS` tenant-scoped tables, `tenants=2`, `orders=0`, `products=12`, `merchantUsers=0`, `memberships=0`.
- **External Backups Preserved (`C:\Projects\commerceos-backups\`):**
  - `commerceos-pre-7d6-v055-20261216.sql`: `1,001,642` bytes
  - `commerceos-pre-7e6-v059-20261217.sql`: `537,525` bytes

---

## 4. Documented Contract Boundaries & Open External / Manual Gates

### Honest Engineering Boundaries

- **Self-serve storefront publication** (`TenantProvisioningService.publishStorefront()`) remains **platform-controlled (Phase `10A`)**; `/onboarding` exposes zero fake publish button.
- **Staff seat entitlements** are not enforced yet in `StaffAdministrationService` (Phase `10E`), and **catalog create/variant/addon/media quotas** remain intentionally fail-closed via `FailClosedEntitlementChecker` (`403`) until Phase `10E`.
- **Invitation resend endpoint** is absent in `MerchantStaffController`; resending requires revoking and issuing a new invite.
- **Presigned S3 export downloads** (`<= 5 min`, capped by artifact expiry) act as temporary bearer URLs until expiry.
- **Analytics & `TAX` CSV exports** provide operational visibility only, not statutory GST filings.
- **Single-state GSTIN v1 coupling** (`UNSUPPORTED_TAX_SCENARIO`) and **ancillary shipping/COD tax rule linkage** (`9G.3`) remain explicit in UI guidance.

### Preserved External & Manual Acceptance Gates (Open)

- `G80 MANUAL_NVDA_PENDING` (manual NVDA / screen-reader walkthrough)
- `REAL_RAZORPAY_TEST_VERIFICATION_PENDING` (live Razorpay sandbox credentials & webhook round-trip)
- `REAL_SHIPROCKET_VERIFICATION_PENDING` (live Shiprocket sandbox credentials & pickup/AWB round-trip)
- `REAL_NOTIFICATION_SENDER_VERIFICATION_PENDING` (real SES/Resend/email sender & invitation link delivery)
- `MAIN_PROTECTED=False` (manual GitHub `main` branch protection rules not configured)
- `R-02` (merchant discovery interviews & pricing validation), `R-03` (Razorpay commercial approval), `R-04` (Shiprocket commercial terms), `R-05` (India CA/GST & DPDP statutory reviews), `R-07` (production cloud host, KMS, S3, ClamAV sizing, email vendor)
- Field Core Web Vitals (`INP`/`LCP`/`CLS` real-user telemetry)
- Razorpay hosted iframe accessibility
- Guest lost-response order recovery UX
- Phase `10D` / `10E` subscriptions, billing & runtime entitlement enforcement
- `1 low | 1 moderate` transitive npm advisories (`0` high/critical)

---

## 5. Closure Statement

- `PHASE 9G COMPLETE — ENGINEERING VERIFIED.`
- `PHASE 9 MERCHANT DASHBOARD COMPLETE.`
- `MILESTONE III — STOREFRONT & MERCHANT UI ENGINEERING COMPLETE, SUBJECT TO DOCUMENTED EXTERNAL AND MANUAL ACCEPTANCE GATES.`
- `NEXT: PHASE 10P — ASSISTED PILOT PRODUCTION LAUNCH & VALIDATION.`
