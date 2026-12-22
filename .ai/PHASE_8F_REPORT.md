# Phase 8F Report — Shopper Authentication, Guest Cart Merge, Customer Account, Orders & After-Sales (`8F.1`–`8F.5`)

- **Overall Checkpoint Status:** `8F.1` (`3133fc8` / `50854238311` `5/5`), `8F.2` (`79ab6bb` + security pin `c970459` / `50993853873` `5/5`), `8F.3` (`e08a894` / `50998877005` `5/5`), and `8F.4` (`97f5587` / `51008790028` `5/5`) Complete & Verified; **`8F.5`** Implemented & Locally Verified (ready for commit & remote CI); `8F.6` remains deferred.
- **Starting Baseline:** Phase 8E closure commit `3ba6955` (`3ba6955a0cc7cb4dadc0b083fdb270670242d147`), remote CI run `50837337390` (`5/5` Passed).

---

## 1. Checkpoint Matrix (`8F.1`–`8F.5`)

| Checkpoint | Implementation | Tests & Verification | Git Commit | Remote CI Run | Status |
|---|---|---|---|---|---|
| 8F.1 | Shopper auth BFF allowlist (`register`, `verify-email`, `verify-email/resend`, `password/reset-request`, `password/reset`) with strict JSON field allowlists & HTTP `202` preservation, `Referrer-Policy: no-referrer` on token routes, `auth-redirects.ts`, `auth-validation.ts` (WCAG `3.3.8` paste + `PasswordService` parity), reusable `AuthLayout`/`PasswordInput`/`LoginForm`/`RegisterForm`/`VerifyEmailView`/`ForgotPasswordForm`/`ResetPasswordForm`, header & mobile nav links, and 6 SSR routes (`/auth/login`, `/auth/register`, `/auth/verify-email`, `/auth/forgot-password`, `/auth/reset-password`, alias `/auth/password/reset`) | Passed (`215/215` workspace Vitest across `46` files [`192/192` storefront across `41` files], `6/6` TS/builds, `LIVE_8F1_ACCEPTANCE_OK` `F01–F14`, `7` inspected PNGs, persistent PG untouched at `V061` / `61` migrations / `orders=0` / `carts=31` / `shoppers=4`) | `3133fc8` (`3133fc8960a5badbacbe351d33849fffb9a8b2df`) | `50854238311` (`5/5` Passed) | **Complete & Verified** |
| 8F.2 | Narrow `POST /api/v1/cart/merge` BFF allowlist (`maxBodyBytes: 0`), `cart-client.ts` `mergeGuestCart`, `cart-merge.ts` outcome/warning classifier + ephemeral single-tab in-memory SPA notice handoff (zero Web Storage/PII/tokens), `CartMergeBanner`, `CartProvider` auth-epoch fencing & `MERGE_RETRY_REQUIRED`/`AMBIGUOUS_NETWORK` reconciliation, `LoginForm` post-login merge boundary, `CartDrawer`/`CartPageView`/`CheckoutPageView` banners, and checkout `"Sign in for saved addresses"` link; plus `<tomcat.version>11.0.29</tomcat.version>` security pin for `CVE-2026-118028` | Passed (`pnpm openapi:check`, `pnpm format:check`, `pnpm -r peers check`, `pnpm typecheck` `6/6`, `pnpm lint` [`0`/`0`], `pnpm test` `219/219` across `47` files [`196/196` storefront across `42` files], `pnpm build` `6/6`, `pnpm audit --audit-level=high` [`1 low \| 1 moderate`], `git diff --check`, `LIVE_8F2_ACCEPTANCE_OK` `F15–F30`, `5` inspected PNGs, persistent PG untouched at `V061` / `orders=0` / `carts=31` / `shoppers=4`) | `79ab6bb` (`79ab6bb246dc6f3703372a1e23719dde36c7af6b`) + `c970459` (`c970459cacc5fa9f3c1b75872e2450c8ff5622a2`) | `50993853873` (`5/5` Passed; `50989994862` caught `CVE-2026-118028`, fixed by `c970459`, OpenAPI job hit transient Maven `429` then passed on `--failed` rerun) | **Complete & Verified** |
| 8F.3 | Narrow `account` BFF allowlist (`PATCH /profile`, `GET`/`PATCH`/`DELETE /addresses/{addressId}`) with strict JSON field allowlists, `If-Match` precondition enforcement, bodyless `DELETE` (`204`), `ETag` forwarding; `packages/api-client` re-exports (`UpdateCustomerAddressRequest`, `UpdateCustomerProfileRequest`); `lib/account/*` reusing checkout validation; protected `/account{,/profile,/addresses,/addresses/new,/addresses/[id]/edit}` routes with SSR auth redirect & zero private HTML leak; `AccountShell`/`AccountDashboardView`/`ProfileForm`/`AddressBookView`/`AccountAddressForm`; header `/account` link (mobile compact icon) & mobile nav links | Passed (`pnpm format:check`, `pnpm -r peers check`, `pnpm typecheck` `6/6`, `pnpm lint` [`0`/`0`], `pnpm test` `225/225` across `49` files [`202/202` storefront across `44` files], `pnpm build` `6/6`, `pnpm audit --audit-level=high` [`1 low \| 1 moderate`], `git diff --check`, `LIVE_8F3_ACCEPTANCE_OK` `F31–F45`, `5` inspected PNGs, persistent PG untouched at `V061` / `orders=0` / `carts=31` / `shoppers=4`) | `e08a894` (`e08a8941c07697be10be3943c2f233ece547a412`) | `50998877005` (`5/5` Passed) | **Complete & Verified** |
| 8F.4 | Backend read-only customer order history/detail (`GET /api/v1/account/orders`, `/{orderId}`), split shipment & tracking timeline (`GET /api/v1/{account,track}/orders/{orderId}/shipments`), independent payment/COD/refund summary (`GET /api/v1/{account,track}/orders/{orderId}/payments`), Redis-backed non-enumerating 6-digit guest OTP verification (`POST /api/v1/track/{challenges,verify}`, `GET /api/v1/track/orders/{orderId}`), `IdentityAuthFilter`/SecurityConfig updates, OpenAPI + `@commerceos/api-client` regeneration; narrow BFF allowlist keeping 8F.5 mutations & guest GST invoices `403`; SSR `/account/orders`, `/account/orders/[orderId]`, `/track` routes; `OrderHistoryView`, `OrderDetailView`, `OrderShipmentsSection`, `GuestOrderTrackView`; nav & confirmation links | Passed (Spotless `889` Java + `7` format, Checkstyle `0`, `ModuleArchitectureTests` `2/2`, `ShopperOrdersAndGuestTrackingIntegrationTest` `2/2`, `pnpm openapi:check`, `pnpm format:check`, `pnpm -r peers check`, `pnpm typecheck` `6/6`, `pnpm lint` [`0`/`0`], `pnpm test` `232/232` across `51` files [`209/209` storefront across `46` files], `pnpm build` `6/6`, `pnpm audit --audit-level=high` [`1 low \| 1 moderate`], `git diff --check`, `LIVE_8F4_ACCEPTANCE_OK` `F46–F69` incl. `F67` recovery, `8` inspected PNGs, persistent PG untouched at `V061` / `orders=0` / `carts=31` / `shoppers=4`) | `97f5587` (`97f5587c1e92e6c72ebf7fa4a0b850035463746b`) | `51008790028` (`5/5` Passed: Hygiene `10s`, Frontend `1m50s`, OpenAPI `1m31s`, Backend `19m56s`, SCA/SBOM/Trivy `3m40s`) | **Complete & Verified** |
| 8F.5 | Backend `GET /api/v1/account/orders/{orderId}/cancellation-requests` (`OrderCancellationService.listForShopperOrder` + `AccountOrderCancellationController`), OpenAPI regeneration + 17 `@commerceos/api-client` re-exports; narrow BFF allowlist for cancellations, returns, exchanges, private return evidence upload/complete/download, and DPDP privacy requests (keeping bare `/api/v1/account/returns`, `/merchant/**`, `/platform/**`, `/auth/mfa/**`, `/webhooks/**`, and guest GST invoices `403`); `lib/{after-sales,privacy}/*`, `components/{after-sales,privacy}/*`; `OrderAfterSalesPanel` wired into `/account/orders/[orderId]`; SSR `/account/returns{,/new,/[returnId]}` & `/account/privacy`; updated `AccountShell`, `AccountDashboardView`, and `MobileNavigation` | Passed (`OrderCancellationPolicyUnitTests` `5/5`, `OrderReturnPolicyUnitTests` `2/2`, `ShopperOrdersAndGuestTrackingIntegrationTest` `2/2`, Spotless + Checkstyle `0`, `pnpm openapi:check`, `pnpm format:check`, `pnpm -r peers check`, `pnpm typecheck` `6/6`, `pnpm lint`, `pnpm test` `238/238` across `53` files [`215/215` storefront across `48` files], `pnpm build` `6/6`, `pnpm audit --audit-level=high` [`1 low \| 1 moderate`], `git diff --check`, `LIVE_8F5_ACCEPTANCE_OK` `F70–F99`, `7` inspected PNGs, persistent PG untouched at `V061` / `orders=0` / `carts=31` / `shoppers=4`) | Pending Commit | Pending Push | Locally Verified |

---

## 2. Audited Backend Endpoint Matrix (`8F.1`–`8F.5`)

| Endpoint | Method | Auth | CSRF | Request Type | Response Type | Checkpoint |
|---|---|---|---|---|---|---|
| `/api/v1/auth/csrf` | `GET` | Public / optional shopper | None | — | `CsrfTokenResponse` (`200`) | Existing (`8A.4`) |
| `/api/v1/auth/session` | `GET` | Optional shopper | None | — | `SessionResponse` (`200`) | Existing (`8A.4`) |
| `/api/v1/auth/login` | `POST` | Pre-auth cookie | `X-CSRF-Token` + `Origin` | `LoginRequest` | `SessionResponse` (`200`, incl. `cartMerge`) | Existing (`8A.4`) + `8F.1` allowlist |
| `/api/v1/auth/logout` | `POST` | Shopper / pre-auth | `X-CSRF-Token` + `Origin` | Empty | `204 No Content` | Existing (`8A.4`) |
| `/api/v1/auth/register` | `POST` | Pre-auth cookie | `X-CSRF-Token` + `Origin` | `RegisterRequest` | `GenericAcceptedResponse` (`202`) | **`8F.1`** |
| `/api/v1/auth/verify-email` | `POST` | Pre-auth cookie | `X-CSRF-Token` + `Origin` | `VerifyEmailRequest` | `GenericAcceptedResponse` (`200`) | **`8F.1`** |
| `/api/v1/auth/verify-email/resend` | `POST` | Pre-auth cookie | `X-CSRF-Token` + `Origin` | `EmailActionRequest` | `GenericAcceptedResponse` (`202`) | **`8F.1`** |
| `/api/v1/auth/password/reset-request` | `POST` | Pre-auth cookie | `X-CSRF-Token` + `Origin` | `EmailActionRequest` | `GenericAcceptedResponse` (`202`) | **`8F.1`** |
| `/api/v1/auth/password/reset` | `POST` | Pre-auth cookie | `X-CSRF-Token` + `Origin` | `PasswordResetRequest` | `GenericAcceptedResponse` (`200`, revokes all sessions) | **`8F.1`** |
| `/api/v1/cart/merge` | `POST` | Shopper + optional guest cookie | `X-CSRF-Token` + `Origin` | Empty (`maxBodyBytes: 0`) | `CartResponse` (`200`, `ETag`) | **`8F.2`** |
| `/api/v1/account/profile` | `GET` / `PATCH` | Shopper | `PATCH`: `X-CSRF-Token` + `Origin` + `If-Match` | `UpdateCustomerProfileRequest` | `CustomerProfileResponse` (`200`, `ETag`) | `GET` existing (`8E.3`); `PATCH` **`8F.3`** |
| `/api/v1/account/addresses` | `GET` / `POST` | Shopper | `POST`: `X-CSRF-Token` + `Origin` | `CreateCustomerAddressRequest` | `CustomerAddressListResponse` / `CustomerAddressResponse` | Existing (`8E.3`) + `8F.3` allowlist |
| `/api/v1/account/addresses/{addressId}` | `GET` / `PATCH` / `DELETE` | Shopper | Mutations: `X-CSRF-Token` + `Origin` (+ `If-Match` on `PATCH`) | `UpdateCustomerAddressRequest` | `CustomerAddressResponse` / `204` | **`8F.3`** |
| `/api/v1/account/orders` | `GET` | Shopper | None | `cursor`, `limit` | `ShopperOrderPageResponse` (`200`) | **`8F.4`** |
| `/api/v1/account/orders/{orderId}` | `GET` | Shopper | None | — | `ShopperOrderDetailResponse` (`200`) | **`8F.4`** |
| `/api/v1/account/orders/{orderId}/shipments` | `GET` | Shopper | None | — | `ShopperShipmentResponse[]` (`200`) | **`8F.4`** |
| `/api/v1/account/orders/{orderId}/payments` | `GET` | Shopper | None | — | `ShopperOrderPaymentSummaryResponse` (`200`) | **`8F.4`** |
| `/api/v1/account/orders/{orderId}/{invoice,invoices,credit-notes}` | `GET` | Shopper owner | None | Optional `shipmentId` on `/invoice` | `OrderInvoice{,List}Response` / `OrderCreditNoteListResponse` (`200`) | Existing backend + **`8F.4`** BFF |
| `/api/v1/track/challenges` | `POST` | Public | `X-CSRF-Token` + `Origin` | `TrackingChallengeRequest` | `TrackingChallengeResponse` (`202`, non-enumerating) | **`8F.4`** |
| `/api/v1/track/verify` | `POST` | Public | `X-CSRF-Token` + `Origin` | `TrackingVerifyRequest` | `ShopperOrderDetailResponse` (`200`, sets `HttpOnly` `cos_guest_order`) | **`8F.4`** |
| `/api/v1/track/orders/{orderId}` | `GET` | Verified guest cookie | None | — | `ShopperOrderDetailResponse` (`200`) | **`8F.4`** |
| `/api/v1/track/orders/{orderId}/{shipments,payments}` | `GET` | Verified guest cookie | None | — | `ShopperShipmentResponse[]` / `ShopperOrderPaymentSummaryResponse` (`200`) | **`8F.4`** |
| `/api/v1/account/orders/{orderId}/cancellation-requests` | `GET` / `POST` | Shopper owner | `POST`: `X-CSRF-Token` + `Origin` + `Idempotency-Key` | `CreateCancellationRequest` | `CancellationResponse[]` / `CancellationResponse` (`200`/`201`) | `POST` existing; `GET` **`8F.5`** |
| `/api/v1/account/returns/orders/{orderId}` | `GET` / `POST` | Shopper owner | `POST`: `X-CSRF-Token` + `Origin` + `Idempotency-Key` | `CreateReturnRequest` | `ReturnResponse[]` / `ReturnResponse` | Existing backend + **`8F.5`** BFF |
| `/api/v1/account/returns/orders/{orderId}/exchanges` | `GET` | Shopper owner | None | — | `ExchangeResponse[]` (`200`) | Existing backend + **`8F.5`** BFF |
| `/api/v1/account/returns/{requestId}/{cancel,exchange}` | `POST` | Shopper owner | `X-CSRF-Token` + `Origin` (+ `Idempotency-Key` on `exchange`) | Empty (`maxBodyBytes: 0`) / `CreateExchangeRequest` | `ReturnResponse` / `ExchangeResponse` | Existing backend + **`8F.5`** BFF |
| `/api/v1/account/returns/{requestId}/evidence/uploads` | `POST` | Shopper owner | `X-CSRF-Token` + `Origin` | `InitiateReturnEvidenceRequest` | `ReturnEvidenceUploadResponse` | Existing backend + **`8F.5`** BFF |
| `/api/v1/account/returns/evidence/{evidenceId}/complete` | `POST` | Shopper owner | `X-CSRF-Token` + `Origin` | Empty (`maxBodyBytes: 0`) | Evidence completion response | Existing backend + **`8F.5`** BFF |
| `/api/v1/account/returns/evidence/{evidenceId}/download` | `GET` | Shopper owner | None | — | `ReturnEvidenceDownloadResponse` (`409` while unscanned/unapproved) | Existing backend + **`8F.5`** BFF |
| `/api/v1/account/privacy-requests` | `GET` / `POST` | Shopper | `POST`: `X-CSRF-Token` + `Origin` | `SubmitPrivacyRequest` | `PrivacyRequestPageResponse` / `PrivacyRequestResponse` | Existing backend + **`8F.5`** BFF |
| `/api/v1/account/privacy-requests/{requestId}` | `GET` | Shopper owner | None | — | `PrivacyRequestResponse` | Existing backend + **`8F.5`** BFF |
| `/api/v1/account/privacy-requests/{requestId}/export` | `GET` | Shopper owner | None | — | `PersonalDataExportResponse` (`200`) | Existing backend + **`8F.5`** BFF |
| `/api/v1/account/returns` (bare), `/api/v1/track/orders/{orderId}/{invoice,invoices,credit-notes}`, `/api/v1/auth/mfa/**`, `/api/v1/merchant/**`, `/api/v1/platform/**`, `/api/v1/webhooks/**` | Any | — | — | — | **Blocked (`403`)** | Permanently blocked / Merchant |

---

## 3. Checkpoint 8F.1 — Shopper Authentication & Session Lifecycle

- **Reused Infrastructure:** `ShopperSessionProvider`, `cookies.ts` (`__Host-cos_shopper`/`cos_shopper`, pre-auth CSRF cookies, guest cart/order cookies), `createBrowserStorefrontClient`, `PublishedStorefrontShell`, `resolveStorefrontShellContext`, `@commerceos/ui` tokens, and `@commerceos/api-client` generated DTOs. Zero backend code or OpenAPI changes required.
- **Exact Backend Contract Nuances Observed:**
  - `AuthController` exposes `/api/v1/auth/password/reset-request` and `/api/v1/auth/password/reset` (not `/forgot-password`/`/reset-password`).
  - `AuthService.requestPasswordReset` emits email links to `/auth/password/reset`; storefront serves the identical `ResetPasswordForm` at both `/auth/reset-password` and `/auth/password/reset` (literal `export const dynamic = "force-dynamic"`).
  - `AuthService.login` already invokes `ShopperCartLoginMergePort.mergeGuestCartOnLogin(...)` post-login and returns `SessionResponse.cartMerge`. During `8F.1`, `/api/v1/cart/merge` remains blocked (`403`) and no merge UI or `CartProvider` reconciliation executes yet; `LoginForm` exposes `onAuthenticated?: (response: SessionResponse) => void | Promise<void>` ready for `8F.2`.
  - `PasswordService` enforces `8–128` chars for `AuthAudience.SHOPPER`, non-blank, no null bytes, breached-password list, and email inequality. Frontend mirrors these checks without blocking paste or trimming passphrases (`WCAG 3.3.8`).
- **Security Controls Verified:**
  - Strict JSON object & field allowlists on all 6 JSON `authMutation` endpoints (`400 UNEXPECTED_REQUEST_FIELD` for `role`, `tenantId`, etc.); HTTP `202` preserved on register/resend/reset-request.
  - `Referrer-Policy: no-referrer` on `/auth/verify-email`, `/auth/reset-password`, and `/auth/password/reset`; `Cache-Control: no-store, private, max-age=0`, `X-Robots-Tag: noindex, nofollow`, and zero `razorpay.com` origins in CSP.
  - One-time verification/reset tokens consumed once (`consumedRef` guard) and stripped immediately from the visible URL bar via `window.history.replaceState`.
  - `resolveSafeAuthRedirect` permits only approved storefront paths and blocks external URLs, `//`, encoded bypasses, backslashes, CRLF, `/api/*`, `/auth/*` loops, `/merchant/*`, `/platform/*`, and sensitive query parameters (`?token=`, `?next=`, etc.).
- **Live Playwright Matrix (`F01`–`F14`, `LIVE_8F1_ACCEPTANCE_OK`):**
  - `F01`/`F12`/`F13` (PASS): Guest login, password paste & visibility toggle (`current-password`), malicious `?next=https://evil.example/phish` redirected safely to `/`.
  - `F02` (PASS): Registration returned `202`, verification-required state, zero auto-login cookie.
  - `F03`/`F04` (PASS): Valid & invalid verification tokens handled cleanly; `?token=` stripped from URL.
  - `F05` (PASS): Invalid credentials preserved entered email.
  - `F06` (PASS): Forgot-password returned identical non-enumerating copy for existing & absent emails.
  - `F07`/`F08` (PASS): Reset via `/auth/password/reset?token=...` stripped token, updated password, rejected consumed replay, rejected old password, accepted new password.
  - `F09`/`F10` (PASS): Session survived reload; logout revoked session & restored header `Sign in`.
  - `F11`/`F14` (PASS): Cross-tenant login rejected on Loomcraft; zero horizontal overflow across `[320, 360, 390, 768, 1024, 1440]` on both Kitroom & Loomcraft; zero CSP violations or console errors.
- **Visual Evidence Inspected (`docs/evidence/phase-8f/8f1-*.png`):** `8f1-login-desktop.png`, `8f1-login-mobile-360.png`, `8f1-register.png`, `8f1-verification-required.png`, `8f1-forgot-password.png`, `8f1-reset-password.png`, `8f1-loomcraft-login.png`.
- **Database Preservation (`NOT APPLICABLE — SCHEMA UNCHANGED`):** Persistent `commerceos-postgres` verified unchanged (`orders=0`, `carts=31`, `shoppers=4`, `flyway=61`); disposable `cos-verify-8f1-pg` removed on exit.
- **Known Limitations & External Gates:** `REAL_NOTIFICATION_SENDER_VERIFICATION_PENDING`, `REAL_RAZORPAY_TEST_VERIFICATION_PENDING`, `REAL_SHIPROCKET_VERIFICATION_PENDING`, `MAIN_PROTECTED=False`, `R-02`–`R-05`, `R-07`, CA/GST & DPDP reviews, and `1 low | 1 moderate` transitive npm advisories remain open.
- **8F.2 Handoff:** Wire `LoginForm`'s `onAuthenticated` hook + `ShopperSessionProvider` into `POST /api/v1/cart/merge`, consume `SessionResponse.cartMerge` warnings/retry state, reconcile `CartProvider`, and handle checkout login quote invalidation.

---

## 4. Checkpoint 8F.2 — Guest Cart Merge & Authentication Continuity

- **Reused Infrastructure:** Existing `AuthService.login()` automatic `mergeGuestCartOnLogin(...)` hook returning `SessionResponse.cartMerge`, `POST /api/v1/cart/merge` idempotent replay/retry endpoint (`lockByIdsAscendingForUpdate` + `MERGED` source status check), `CartProvider`, `CartDrawer`, `CartPageView`, `CheckoutPageView`, `CheckoutContactSection`, `LoginForm`, `InMemoryCsrfManager`, and cross-tab invalidation channel. Zero backend code or schema changes required.
- **Orchestration & Security Guarantees:**
  - `proxy-policy.ts` allows ONLY `POST /api/v1/cart/merge` (`cartMutation`, `maxBodyBytes: 0`); `GET` -> `405`, missing CSRF -> `403`, unauthenticated -> `401`. Account `PATCH`/`DELETE` routes and deferred `orders`/`returns`/`privacy-requests` remain blocked.
  - Normal login uses backend `SessionResponse.cartMerge` without firing a redundant `POST /api/v1/cart/merge`. Explicit `POST /api/v1/cart/merge` fires only on `MERGE_RETRY_REQUIRED` or manual retry.
  - `authEpochRef`, `snapshotSeqRef`, and `mergeInFlightRef` fence concurrent merge attempts and discard stale cross-session/logout responses. On `AMBIGUOUS_NETWORK` / `VERSION_CONFLICT`, `CartProvider` reconciles `GET /api/v1/cart` and displays `OUTCOME_UNKNOWN` (`"Check bag status"`) instead of blindly duplicating merges.
  - Because `PublishedStorefrontShell` mounts a `CartProvider` per route, `cart-merge.ts` keeps an ephemeral single-tab in-memory notice handoff (`60s` TTL, strictly non-PII status/warnings, scoped to `AUTH:<displayName>:<emailMasked>`, zero Web Storage/cookies/tokens) so `CartMergeBanner` survives SPA redirects (`/auth/login` -> `/cart` or `/checkout`) and clears immediately on dismiss, logout, or shopper switch.
- **Known Limitations:** Known Phase 8E lost-order-response guest-order-cookie limitation remains deferred to `8F.4`. Visual check on `8f2-mobile-cart-merge.png` noted minor `360px` header brand truncation when authenticated display names are long (scheduled to be refined in `8F.3` when updating `StorefrontAccountAction.tsx` to link to `/account`).
- **Live Playwright Matrix (`F15`–`F30`, `LIVE_8F2_ACCEPTANCE_OK`):**
  - `F15`/`F16`/`F22`/`F24`/`F25`/`F30` (PASS): Guest-only cart merged on login (`2` units synced across header/banner/cart); reload preserved `2` units; fresh anonymous account-only login performed `0` `/api/v1/cart/merge` calls; concurrent + replayed `POST /api/v1/cart/merge` stayed idempotent at `2` units.
  - `F17`/`F18`/`F19`/`F21` (PASS): Combined `4` distinct cart lines (`6` units), merged identical SKU `KR-EMCP-ONE` (`2+1=3`), preserved distinct `RAHUL` and `KAVYA` customizations (`+₹150.00/unit`), and kept winning account coupon `KIT10` (`−₹500.00`) while displaying the backend warning that `GUEST5` was replaced.
  - `F20` (PASS): Temporarily capped `KR-EMCP-ONE` stock to `5` in disposable PG (`3+4=7 > 5`); merge capped total to `5` units and rendered `[data-slot="cart-merge-warnings"]`.
  - `F23` (PASS): Aborted `POST /api/v1/cart/merge` after `MERGE_RETRY_REQUIRED` login interception (`mergeAborts=1`); displayed `OUTCOME_UNKNOWN` recovery alert (`"Check bag status"`) and recovered authoritative `6` units after reload.
  - `F26`/`F27` (PASS): Checkout `"Sign in for saved addresses"` -> `/auth/login?next=/checkout` -> merged bag (`7` units, `KIT10` applied) on `/checkout` with `checkout-place-order-btn` disabled until fresh quote calculation.
  - `F28`/`F29` (PASS): Logout -> Shopper B saw `0` units (zero leak); Kitroom guest cart cookie replayed against Loomcraft `POST /api/v1/cart/merge` yielded `0` units.
  - Side-effect check: `orders=0`, `stock_reservations=0`, `coupon_redemptions=0`, zero CSP violations, zero console errors.
- **Visual Evidence Inspected (`docs/evidence/phase-8f/8f2-*.png`):** `8f2-merged-cart.png`, `8f2-cart-merge-warnings.png`, `8f2-mobile-cart-merge.png`, `8f2-merge-recovery.png`, `8f2-authenticated-checkout.png`.
- **Database Preservation (`NOT APPLICABLE — SCHEMA UNCHANGED`):** Persistent `commerceos-postgres` verified unchanged (`orders=0`, `carts=31`, `shoppers=4`, `flyway=61`); disposable `cos-verify-8f2-pg` removed on exit.
- **8F.3 Handoff:** Extend BFF allowlist for `PATCH /api/v1/account/profile` and `GET`/`PATCH`/`DELETE /api/v1/account/addresses/{addressId}` with `If-Match` + `ETag` propagation, add protected `/account` layout and `/account{,/profile,/addresses,/addresses/new,/addresses/[id]/edit}`, refine `360px` authenticated header name truncation in `StorefrontAccountAction.tsx`, and verify `F31–F45`.

---

## 5. Checkpoint 8F.3 — Customer Account, Profile & Address Management

- **Reused Infrastructure:** Existing `AccountController` (`/api/v1/account/{profile,addresses}`), `CustomerDtos` generated types (re-exported `UpdateCustomerAddressRequest` & `UpdateCustomerProfileRequest` in `@commerceos/api-client`), `checkout-validation.ts` & `INDIA_STATE_OPTIONS`, `resolveStorefrontShellContext`, `buildLoginUrlWithNext`, `resolveSsrCartState`, `ShopperSessionProvider`, and `@commerceos/ui` (`Dialog`, `Badge`, `Checkbox`, `EmptyState`, `Breadcrumb`, etc.). Zero backend code or schema changes required.
- **Security & BFF Controls:**
  - `proxy-policy.ts` + `bff-proxy.ts` allow ONLY `GET`/`PATCH /api/v1/account/profile`, `GET`/`POST /api/v1/account/addresses`, and `GET`/`PATCH`/`DELETE /api/v1/account/addresses/{uuid}` (`maxBodyBytes: 0` on `DELETE`, strict UUID validation -> `400`, wrong method -> `405`).
  - Strict JSON field allowlists reject `tenantId`, `customerId`, `normalizedEmail`, `emailVerified`, `status`, `version`, etc. (`400 UNEXPECTED_REQUEST_FIELD`); `PATCH` requires numeric `If-Match` (`412 PRECONDITION_FAILED`); `ETag` is sanitized and propagated on account responses; `/api/v1/account/{orders,returns,privacy-requests}/**` remain strictly blocked `403`.
  - Every `/account/**` SSR route calls `requireAuthenticatedAccountShell(headers, pathname)` before fetching private data: `ANONYMOUS` and `SESSION_EXPIRED` redirect cleanly (`307`) to `/auth/login?next=...` (with `&reason=expired` where applicable), `Cache-Control: no-store, private, max-age=0`, `X-Robots-Tag: noindex, nofollow`, zero private HTML/RSC serialized.
- **UX & Responsive Details:**
  - `AccountShell` includes ONLY working routes (`Overview`, `Profile`, `Addresses`, `Continue shopping`, `Sign out`) with no fake order/loyalty/returns placeholders.
  - `ProfileForm` keeps `normalizedEmail` read-only with a link to `/auth/forgot-password` for password resets, supports `clearPhone: true` when removing an existing phone, tracks dirty state, recovers `412` conflicts via `Reload latest`, and syncs `ShopperSessionProvider` live.
  - `AddressBookView` + `AccountAddressForm` handle default badges, `Set as default`, accessible delete confirmation `Dialog` (reflecting backend auto-promotion of earliest remaining address), `clearLine2: true` on edit, and clear distinction between Indian address validity and checkout PIN serviceability.
  - `StorefrontAccountAction` links authenticated shoppers to `/account` and hides the long display name below `sm:` so `360px` mobile headers preserve readable branding.
- **Live Playwright Matrix (`F31`–`F45`, `LIVE_8F3_ACCEPTANCE_OK`):**
  - `F31` (PASS): Authenticated `/account` dashboard rendered name, masked/account email, `Verified email` badge, profile & address summaries.
  - `F32` (PASS): Anonymous GET across all 5 `/account/**` routes redirected to `/auth/login` with `no-store` and zero leaked text; deferred `/api/v1/account/{orders,returns,privacy-requests}` returned `403`.
  - `F33`/`F34` (PASS): Invalid phone preserved edited display name; valid save persisted across reload & updated header; stale `If-Match: "1"` returned `412`.
  - `F35`/`F36`/`F37`/`F38` (PASS): Created 2 addresses, edited clearing optional `line2`, promoted second address to default, deleted default via confirmation `Dialog` with backend promoting earliest remaining address back to default.
  - `F39`/`F40` (PASS): Checkout reflected the synced default Studio address (`560001`) and kept order placement disabled until quote calculation.
  - `F41`/`F42` (PASS): Cross-customer (`Shopper B`) and cross-tenant (`Loomcraft`) IDOR attempts against `Shopper A`'s `addressId` returned `404` on BFF `GET`/`DELETE` and SSR `/edit`.
  - `F43`/`F44`/`F45` (PASS): Logout redirected subsequent `/account` visit back to `/auth/login`; zero horizontal overflow across `[320, 360, 390, 768, 1024, 1440]`; Loomcraft `/account` rendered independent teal theme; zero CSP violations or console errors.
- **Visual Evidence Inspected (`docs/evidence/phase-8f/8f3-*.png`):** `8f3-account-dashboard.png`, `8f3-account-profile.png`, `8f3-account-addresses.png`, `8f3-account-mobile-360.png`, `8f3-loomcraft-account.png`.
- **Database Preservation (`NOT APPLICABLE — SCHEMA UNCHANGED`):** Persistent `commerceos-postgres` verified unchanged (`orders=0`, `carts=31`, `shoppers=4`, `flyway=61`); disposable `cos-verify-8f3-pg` removed on exit.

---

## 6. Security Fix During 8F.2 CI — `CVE-2026-118028`

- **Finding:** Trivy container/SBOM scan in CI run `50989994862` flagged `org.apache.tomcat.embed:tomcat-embed-core` `11.0.27` (`CVE-2026-118028`, CRITICAL, fixed in `11.0.29`).
- **Remediation:** Pinned `<tomcat.version>11.0.29</tomcat.version>` in `apps/backend/pom.xml` (commit `c970459`), upgrading `tomcat-embed-core`, `tomcat-embed-el`, and `tomcat-embed-websocket` uniformly to `11.0.29`. Verified locally (`Spotless`, `Checkstyle`, `package`, `CycloneDX BOM 184`) and remotely in CI run `50993853873` (`5/5` Passed: `Backend` `15m0s`, `SCA/SBOM/Trivy` `2m58s`, `Frontend` `1m38s`, `OpenAPI` `1m16s` after transient Maven Central `429` rerun, `Hygiene` `8s`).

---

## 7. Checkpoint 8F.4 — Order History, Details, Split Shipments, Invoices & Verified Guest Tracking

- **Backend Additions (Zero Schema Changes — `V061` / `61` migrations / `80` `FORCE RLS` preserved):**
  - `AccountOrderController` (`GET /api/v1/account/orders`, `GET /api/v1/account/orders/{orderId}`), `ShopperOrderQueryService`, `ShopperOrderDtos`, `OrderJdbcRepository` (`findByDisplayNumber`, `listShopperOrders` keyset pagination).
  - `AccountOrderShipmentController` (`GET /api/v1/{account,track}/orders/{orderId}/shipments`) with split item quantities, tracking event history, invoice reference, and `https://`-only `trackingUrl` sanitization.
  - `AccountOrderPaymentController` (`GET /api/v1/{account,track}/orders/{orderId}/payments`) separating `paymentStatus` (`CAPTURED`, `PENDING_PAYMENT`, `COD_DUE`, `COD_COLLECTED`, `COD_RECONCILED`, `REFUND_PENDING`, `PARTIALLY_REFUNDED`, `REFUNDED`), captured paise, COD expected/collected amounts, and refund list.
  - `GuestOrderTrackingController`, `GuestOrderTrackingService`, `GuestTrackingGrantStore` (Redis-backed SHA-256 hashed 6-digit OTP `cos:track:otp:{tenantId}:{orderId}`, 10m TTL, max 5 attempts, 60s cooldown, atomic single-use delete, 30m random 64-hex tracking grants `cos:track:grant:{sha256(token)}` issued as `HttpOnly` `cos_guest_order`/`__Host-cos_guest_order` cookie, `PublicRateLimiter` `5/15m` challenge & `10/15m` verify).
  - `OrderPaymentAccessService.authorizeOrderRead(...)` accepting authenticated owner (`ROLE_SHOPPER`, `!historicalCustomerExcluded`), DB `orders.guest_access_hash`, OR Redis tracking grant. `IdentityAuthFilter`, `OrderSecurityConfigurer`, `FulfilmentSecurityConfigurer`, and `PaymentsSecurityConfigurer` updated cleanly.
  - `AccountOrderInvoiceController` (`invoice`, `invoices`, `credit-notes`) stays strictly authenticated-owner only; verified guest tracking does NOT expose GST invoice PDFs.
- **OpenAPI & Frontend Additions:**
  - Regenerated `packages/api-client/openapi/openapi.json` & `src/generated/*`, re-exported 22 new types; `pnpm openapi:check` passed.
  - Narrow BFF allowlist (`proxy-policy.ts`, `bff-proxy.ts`) with strict JSON allowlists on `POST /api/v1/track/{challenges,verify}`, `Origin` + `X-CSRF-Token`, `no-store`, and `Domain=` cookie stripping; `cancellation-requests`, `returns`, `privacy-requests`, and guest invoice routes remain `403`.
  - Routes: `/account/orders`, `/account/orders/[orderId]` (`allowLoopbackHttpDownload={guard.scheme === "http"}` for local MinIO while keeping HTTPS production strictly `https:`-only), and `/track` (`force-dynamic`, `noindex, nofollow`).
  - Components: `OrderHistoryView`, `OrderDetailView` (with `afterSalesSlot` ready for `8F.5`), `OrderShipmentsSection`, `GuestOrderTrackView`; added navigation links in `AccountShell`, `AccountDashboardView`, `MobileNavigation`, and `CheckoutConfirmationView`.
- **Phase 8E Lost-Response Limitation (`F67`):** Verified via live Playwright that when a guest order commits (`ORD-2026-00003`) and its HTTP response / `cos_guest_order` cookie is discarded, `/checkout/confirmation?orderId=...` denies access safely, and `/track` recovers that exact order via `orderNumber` + `email` + OTP verification without creating a duplicate order. *Honest limitation:* because real email delivery remains `REAL_NOTIFICATION_SENDER_VERIFICATION_PENDING` and there is intentionally no email-only order discovery endpoint, recovery requires knowing the `orderNumber`.
- **Live Playwright Matrix (`F46`–`F69`, `LIVE_8F4_ACCEPTANCE_OK`):**
  - `F46` (PASS): Anonymous `/account/orders` & `/account/orders/{id}` redirected `307` -> `/auth/login` with `no-store`; deferred `8F.5` and guest invoice routes returned `403`.
  - `F47` (PASS): Authenticated empty order history rendered honestly.
  - `F48`–`F50` (PASS): Placed real `PREPAID` (`ORD-2026-00001`) and `COD` (`ORD-2026-00002`) orders; mutated catalog title in disposable PG clone and confirmed historical order snapshots stayed intact.
  - `F51`–`F58` (PASS): Rendered `2 split shipments` (`BlueDart` `DELIVERED` + `Delhivery` `DELIVERY_EXCEPTION`), kept `Order: In fulfilment` and `Payment: Cash due on delivery` independent, rendered real `InvoicePdfRenderer` invoice `READY` PDF download URL from MinIO (`commerceos-quarantine`).
  - `F59`–`F67` (PASS): Non-enumerating `202` challenge, wrong OTP `422`, valid OTP issued `HttpOnly` cookie, replay rejected `422`, guest GST invoice section hidden, cross-order `404`, and `F67` lost-response recovery (`ORD-2026-00003`, zero duplicate orders).
  - `F68`–`F69` (PASS): Shopper B & Loomcraft IDOR attempts returned `404`; Loomcraft rendered independent teal orders view; zero horizontal overflow across `[320, 360, 390, 768, 1024, 1440]`; zero CSP violations or console errors.
- **Visual Evidence Inspected (`docs/evidence/phase-8f/8f4-*.png`):** `8f4-order-history.png`, `8f4-order-details.png`, `8f4-partial-shipments.png`, `8f4-invoice-download.png`, `8f4-guest-track-request.png`, `8f4-guest-track-verification.png`, `8f4-guest-tracking-mobile.png`, `8f4-loomcraft-orders.png`.
- **Database Preservation (`NOT APPLICABLE — SCHEMA UNCHANGED`):** Persistent `commerceos-postgres` verified unchanged (`orders=0`, `carts=31`, `shoppers=4`, `flyway=61`); disposable `cos-verify-8f4-pg` removed on exit.

---

## 8. Checkpoint 8F.5 — Cancellations, Returns, Evidence, Exchanges & DPDP Privacy

- **Backend Additions (Zero Schema Changes — `V061` / `61` migrations / `80` `FORCE RLS` preserved):**
  - `OrderCancellationService.listForShopperOrder(...)` calling `paymentAccessPort.authorizeOrderRead(...)` + `cancellationRepository.findByOrderId(tenantId, orderId)`.
  - `AccountOrderCancellationController` adding `GET /api/v1/account/orders/{orderId}/cancellation-requests` (`Cache-Control: no-store, private`).
  - `ShopperOrdersAndGuestTrackingIntegrationTest` extended to assert `200 []` with `no-store` for owner and `404` for Shopper B & Loomcraft.
  - Verified existing `OrderCancellationPolicyUnitTests` (`5/5`), `OrderReturnPolicyUnitTests` (`2/2`), `ShopperOrdersAndGuestTrackingIntegrationTest` (`2/2`), Spotless clean, Checkstyle `0` violations, and backend JAR rebuild.
- **OpenAPI & Frontend Additions:**
  - Regenerated `packages/api-client/openapi/openapi.json` & `src/generated/*`, added 17 DTO re-exports in `packages/api-client/src/index.ts`; `pnpm openapi:check` passed.
  - Narrow BFF allowlist (`proxy-policy.ts`, `bff-proxy.ts`) enforcing `Origin`, `X-CSRF-Token`, `Idempotency-Key` on `POST` mutations (`cancellation-requests`, `returns/orders/{id}`, `returns/{id}/exchange`), strict JSON field allowlists (`resolveAllowedAccountBodyKeys`), `maxBodyBytes: 0` on `cancel` and `evidence/{id}/complete`, strict UUID validation, and `no-store`. Kept bare `/api/v1/account/returns`, `/merchant/**`, `/platform/**`, `/auth/mfa/**`, `/webhooks/**`, and guest GST invoices `403`.
  - Libs: `src/lib/after-sales/{after-sales-format,after-sales-client,after-sales-server}.ts`, `src/lib/privacy/{privacy-client,privacy-server}.ts`.
  - Components: `OrderAfterSalesPanel` (wired into `/account/orders/[orderId]` via `afterSalesSlot`), `ReturnsIndexView`, `ReturnCreateView`, `ReturnDetailView`, and `PrivacyRequestsView`.
  - Routes: `/account/returns`, `/account/returns/new`, `/account/returns/[returnId]`, and `/account/privacy` (`force-dynamic`, `noindex, nofollow`). Updated `AccountShell`, `AccountDashboardView`, and `MobileNavigation`.
- **Honest Implementation Limitations Recorded:**
  - `ReturnEvidenceService` quarantines uploads (`QUARANTINE` -> ClamAV `1.5.5` -> magic bytes -> `MEDIA`). Existing `ReturnEvidenceSecurityAndClamAvIntegrationTest` verifies ClamAV clean + EICAR rejection. Without ClamAV running locally (3583 MB Docker VM RAM budget), `complete` fails closed and unapproved `GET .../evidence/{id}/download` returns `409`.
  - Existing `ReturnResponse` DTO does not include persisted evidence metadata rows across full reloads, so `ReturnDetailView` shows uploaded evidence status within the current session only.
  - `PrivacyRequestType` supports `ACCESS | EXPORT | CORRECTION | DELETE` (statutory GST invoice retention warning displayed in the `DELETE` confirmation dialog).
- **Live Playwright Matrix (`F70`–`F99`, `LIVE_8F5_ACCEPTANCE_OK`):**
  - `F70`–`F72` (PASS): Anonymous redirects `307` with `no-store` across `/account/returns*` & `/account/privacy`; blocked BFF routes returned `403`.
  - `F73`–`F77` (PASS): Submitted full cancellation (`cancellationStatus: "APPLIED"`), order persisted `CANCELLED` across reload, `GET .../cancellation-requests` returned `1` record.
  - `F78`–`F89` (PASS): Delivered order -> `/account/returns/new` -> created return `5ba88c9f-42ff-46d0-b2c4-75df9193b294` -> `/account/returns/[id]` -> `/account/returns` index -> initiated private evidence upload -> confirmed unapproved download blocked `409` -> withdrew return cleanly.
  - `F90`–`F96` (PASS): Submitted `EXPORT` privacy request, fetched personal data JSON (`200`, zero secret fields), verified `DELETE` dialog displays statutory GST invoice retention notice.
  - `F97`–`F99` (PASS): Shopper B & Loomcraft IDOR attempts returned `404`; Loomcraft rendered independent teal privacy view; zero horizontal page overflow across `[320, 360, 390, 768, 1024, 1440]`; zero CSP violations or console errors.
- **Visual Evidence Inspected (`docs/evidence/phase-8f/8f5-*.png`):** `8f5-order-cancellation.png`, `8f5-return-create.png`, `8f5-return-detail-evidence.png`, `8f5-returns-index.png`, `8f5-privacy-requests.png`, `8f5-privacy-mobile.png`, `8f5-loomcraft-privacy.png`. *(Note: at `390px` in `8f5-privacy-mobile.png`, the account pill nav uses intentional `overflow-x-auto` scrolling with zero page-level overflow.)*
- **Database Preservation (`NOT APPLICABLE — SCHEMA UNCHANGED`):** Persistent `commerceos-postgres` verified unchanged (`orders=0`, `carts=31`, `shoppers=4`, `flyway=61`); disposable `cos-verify-8f5-pg` removed on exit.

---

## 9. Open Gates & Phase 8F.6 Handoff

- **Open External/Deferred Gates:** `REAL_RAZORPAY_TEST_VERIFICATION_PENDING`, `REAL_SHIPROCKET_VERIFICATION_PENDING`, `REAL_NOTIFICATION_SENDER_VERIFICATION_PENDING`, `MAIN_PROTECTED=False`, `R-02`–`R-05`, `R-07`, CA/GST & DPDP statutory reviews, and `1 low | 1 moderate` transitive npm advisories.
- **Next Checkpoint (`8F.6`):** Phase 8F final closure audit — cross-checkpoint auth/cart-merge/account/orders/after-sales/privacy regression, full backend verification, accessibility/CSP/tenant-isolation check, finalize `8F.5` commit/CI references, and formally close Phase 8F before `8G`.
