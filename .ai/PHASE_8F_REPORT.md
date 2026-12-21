# Phase 8F Report — Shopper Authentication, Guest Cart Merge & Customer Account (`8F.1`–`8F.3`)

- **Overall Checkpoint Status:** `8F.1` Implemented & Locally Verified (ready for commit & remote CI); `8F.2` and `8F.3` queued after `8F.1` remote CI passes; `8F.4`–`8F.6` remain deferred.
- **Starting Baseline:** Phase 8E closure commit `3ba6955` (`3ba6955a0cc7cb4dadc0b083fdb270670242d147`), remote CI run `50837337390` (`5/5` Passed).

---

## 1. Checkpoint Matrix (`8F.1`–`8F.3`)

| Checkpoint | Implementation | Tests & Verification | Git Commit | Remote CI Run | Status |
|---|---|---|---|---|---|
| 8F.1 | Shopper auth BFF allowlist (`register`, `verify-email`, `verify-email/resend`, `password/reset-request`, `password/reset`) with strict JSON field allowlists & HTTP `202` preservation, `Referrer-Policy: no-referrer` on token routes, `auth-redirects.ts`, `auth-validation.ts` (WCAG `3.3.8` paste + `PasswordService` parity), reusable `AuthLayout`/`PasswordInput`/`LoginForm`/`RegisterForm`/`VerifyEmailView`/`ForgotPasswordForm`/`ResetPasswordForm`, header & mobile nav links, and 6 SSR routes (`/auth/login`, `/auth/register`, `/auth/verify-email`, `/auth/forgot-password`, `/auth/reset-password`, alias `/auth/password/reset`) | Passed (`pnpm format:check`, `pnpm -r peers check`, `pnpm typecheck` `6/6`, `pnpm lint` [`0`/`0`], `pnpm test` `215/215` across `46` files [`192/192` storefront across `41` files], `pnpm build` `6/6`, `pnpm audit --audit-level=high` [`1 low \| 1 moderate`], `LIVE_8F1_ACCEPTANCE_OK` `F01–F14`, `7` inspected PNGs, persistent PG untouched at `V061` / `61` migrations / `orders=0` / `carts=31` / `shoppers=4`) | Pending Commit | Pending Push | Locally Verified |

---

## 2. Audited Backend Endpoint Matrix (`8F.1`–`8F.3`)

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
| `/api/v1/cart/merge` | `POST` | Shopper + optional guest cookie | `X-CSRF-Token` + `Origin` | Empty | `CartResponse` (`200`, `ETag`) | Deferred to `8F.2` (`403` in `8F.1`) |
| `/api/v1/account/profile` | `GET` / `PATCH` | Shopper | `PATCH`: `X-CSRF-Token` + `Origin` + `If-Match` | `UpdateCustomerProfileRequest` | `CustomerProfileResponse` (`200`, `ETag`) | `GET` existing (`8E.3`); `PATCH` deferred to `8F.3` |
| `/api/v1/account/addresses` | `GET` / `POST` | Shopper | `POST`: `X-CSRF-Token` + `Origin` | `CreateCustomerAddressRequest` | `CustomerAddressListResponse` / `CustomerAddressResponse` | Existing (`8E.3`) |
| `/api/v1/account/addresses/{addressId}` | `GET` / `PATCH` / `DELETE` | Shopper | Mutations: `X-CSRF-Token` + `Origin` (+ `If-Match` on `PATCH`) | `UpdateCustomerAddressRequest` | `CustomerAddressResponse` / `204` | Deferred to `8F.3` |
| `/api/v1/account/{orders,returns,privacy-requests}/**`, `/api/v1/auth/mfa/**` | Any | — | — | — | **Blocked (`403`)** | Deferred (`8F.4`–`8F.5` / Merchant) |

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
