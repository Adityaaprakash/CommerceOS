# Phase 8E Report — Cart, Checkout Preparation & Quotations (`8E.1`–`8E.3`)

- **Current Status:** Checkpoint **8E.1** Implemented & Locally Verified (ready to commit/push for CI gate); Checkpoints **8E.2–8E.3** pending sequential execution; **8E.4–8E.6** explicitly deferred.
- **Starting Baseline:** Phase 8D closure commit `ef91002` (`ef91002efe2f96748433fd38cf2dc5ed36618ade`), remote CI run `50638616079` (`5/5` passed).

## 1. Checkpoint Progress Matrix (`8E.1`–`8E.3`)

| Checkpoint | Implementation | Tests & Verification | Git Commit | Remote CI Run | Status |
|---|---|---|---|---|---|
| 8E.1 | Complete | Passed (`DevDemoSeedersIntegrationTest` `2/2`, `OpenApiContractSyncTest` `1/1`, Spotless & Checkstyle `0` violations, `pnpm openapi:check`, `pnpm format:check`, `pnpm -r peers check`, `pnpm typecheck` `6/6`, `pnpm lint` [`0` errors/`0` warnings], `pnpm test` [`38` files / `167/167` passed: `145/145` `@commerceos/storefront` across `33` files], `pnpm build` `6/6`, `pnpm audit --audit-level=high` [`0` high/critical], live Spring Boot + PostgreSQL + Redis + MinIO + Chromium `LIVE_8E1_ACCEPTANCE_OK`, `2` inspected `docs/evidence/phase-8e/8e1-*.png` captures, `V061` / `61` migrations / `80` `FORCE RLS` / `0` orders, payments, or stock reservations) | Pending | Pending | Ready to Commit |
| 8E.2 | Pending | — | — | — | Pending |
| 8E.3 | Pending | — | — | — | Pending |

## 2. Backend Cart Contract Audit (`CartController` / `CartDtos` / `IdentityAuthFilter`)

| Route | Method | Request DTO | Response DTO | Session Credentials | CSRF Requirement | Concurrency / Version | Idempotency / Protection | Expected Error States |
|---|---|---|---|---|---|---|---|---|
| `/api/v1/cart` | `GET` | — | `CartResponse` (`ETag: "<version>"` when `version >= 1`) | Optional `__Host-cos_shopper`/`cos_shopper` OR `__Host-cos_guest_cart`/`cos_guest_cart` | None (safe read) | `REPEATABLE READ` DB tx | Non-mutating read; returns `status: "EMPTY"` without allocating a DB cart when none exists | `401 AUTHENTICATION_REQUIRED` (clears invalid/expired guest cookie), `403 TENANCY_NOT_RESOLVED` / `AUDIENCE_MISMATCH` |
| `/api/v1/cart/items` | `POST` | `AddCartItemRequest` (`{ variantId, quantity, selections? }`) | `CartResponse` (`Set-Cookie` on first guest cart + `ETag`) | Optional shopper or guest cart cookie; initializes guest cart on first mutation | Required: `Origin` + `X-CSRF-Token` (session or pre-auth CSRF) | Row-level cart lock + monotonic `GREATEST(created_at, updated_at, :now)` | Backend merges identical `(variantId, configurationHash)` lines; frontend fences duplicate clicks & reconciles ambiguous failures | `400`, `401`, `403`, `409 STOCK_UNAVAILABLE`, `422 VALIDATION_FAILED` |
| `/api/v1/cart/items/{itemId}` | `PATCH` | `UpdateCartItemQuantityRequest` (`{ quantity }`) | `CartResponse` (`ETag`) | Shopper session OR guest cart cookie | Required: `Origin` + `X-CSRF-Token` | Required `If-Match: "<version>"` (`412 PRECONDITION_FAILED` on mismatch) | Frontend passes current `cart.version` and fences concurrent updates | `401`, `403`, `404`, `409 STOCK_UNAVAILABLE`, `412 PRECONDITION_FAILED`, `422` |
| `/api/v1/cart/items/{itemId}` | `DELETE` | — | `CartResponse` (`ETag`) | Shopper session OR guest cart cookie | Required: `Origin` + `X-CSRF-Token` | Optional `If-Match` header (`412` on mismatch) | Fenced per-cart mutation with `If-Match` when `version >= 1` | `401`, `403`, `404`, `412` |
| `/api/v1/cart` | `DELETE` | — | `CartResponse` | Shopper session OR guest cart cookie | Required: `Origin` + `X-CSRF-Token` | Row-level cart lock | Fenced single in-flight clear | `401`, `403`, `404` |
| `/api/v1/cart/coupon` | `PUT` / `DELETE` | `ApplyCartCouponRequest` | `CartResponse` | — | — | — | Deferred until `8E.3` (blocked `403` in `8E.1`) | `403 PROXY_ROUTE_FORBIDDEN` in `8E.1` |
| `/api/v1/cart/merge` | `POST` | — | `CartResponse` | — | — | — | Deferred to Phase `8F` (blocked `403`) | `403 PROXY_ROUTE_FORBIDDEN` |

## 3. Checkpoint 8E.1 — Cart Infrastructure, Sessions, Secure Mutations & PDP Handoff

- **Guest Cart Session Security & Initialization Policy (`cookies.ts`, `cart-server.ts`):**
  - Extended `APPROVED_SHOPPER_COOKIE_NAMES` in [`cookies.ts`](file:///c:/Projects/CommerceOS/apps/storefront/src/lib/security/cookies.ts) with `GUEST_CART_COOKIE_NAMES` (`__Host-cos_guest_cart`, `cos_guest_cart`), stripping `Domain=` and enforcing `Path=/`, `HttpOnly`, `SameSite=Lax`, and `Secure` (for `__Host-` / HTTPS).
  - Deterministic zero-allocation browsing in [`cart-server.ts`](file:///c:/Projects/CommerceOS/apps/storefront/src/lib/cart/cart-server.ts): requests without `cos_shopper`/`cos_guest_cart` resolve `EMPTY_CART_BOOTSTRAP` immediately without calling Spring Boot or allocating DB carts. Requests with cart/session cookies call `GET /api/v1/cart` with HMAC-signed `X-Internal-Tenant-Host`, recovering safely on `401` (`EXPIRED` + `needsCookieClear`) and distinguishing outages (`UNAVAILABLE`).
- **Default-Deny Cart BFF (`proxy-policy.ts`, `bff-proxy.ts`, `headers.ts`):**
  - Allowlisted exact `8E.1` endpoints (`GET`/`DELETE /api/v1/cart`, `POST /api/v1/cart/items`, `PATCH`/`DELETE /api/v1/cart/items/{uuid}`) while keeping `/api/v1/cart/merge`, `/api/v1/cart/coupon`, `/api/v1/checkout/**`, `/api/v1/merchant/**`, `/api/v1/platform/**`, `/api/v1/account/**`, and `/api/v1/payments/**` blocked (`403`).
  - Enforces same-origin `Origin`/`Referer`, `X-CSRF-Token`, bounded JSON bodies, validated numeric `If-Match` (`412` when missing/invalid on `PATCH`), sanitized `ETag` & `Set-Cookie` forwarding (including `401` cookie clears), and `Cache-Control: no-store, private, max-age=0`.
- **Typed Cart Data Layer, State & Concurrency (`lib/cart/*`, `CartProvider.tsx`, `StorefrontCartIndicator.tsx`):**
  - Reuses generated `@commerceos/api-client` types (`AddCartItemRequest`, `CartResponse`, `CartItemResponse`, etc.) in [`cart-contract.ts`](file:///c:/Projects/CommerceOS/apps/storefront/src/lib/cart/cart-contract.ts), mapping `Phase8ECartHandoff` strictly to `{ variantId, quantity, selections }` without client prices, hashes, or tenant IDs.
  - `InMemoryCsrfManager` (`cart-session.ts`) keeps CSRF tokens strictly in memory (zero `localStorage`/`sessionStorage`) and broadcasts non-sensitive `BroadcastChannel` invalidation signals keyed by `senderId` + `host` so peer tabs reconcile without self-echo or token sharing.
  - [`CartProvider.tsx`](file:///c:/Projects/CommerceOS/apps/storefront/src/components/cart/CartProvider.tsx) maintains a single authoritative snapshot across header, PDP, and upcoming drawer/cart page, fences in-flight mutations, preserves sequence ordering (`snapshotSeqRef`), refreshes after `412 PRECONDITION_FAILED` or ambiguous network failures without blind `POST` retries, and updates [`StorefrontCartIndicator.tsx`](file:///c:/Projects/CommerceOS/apps/storefront/src/components/layout/StorefrontCartIndicator.tsx) (rendering `UNAVAILABLE` distinctly from `EMPTY`).
- **PDP Add to Bag & Local Seeder Fix (`ProductConfigurationShell.tsx`, `StickyMobilePurchaseBar.tsx`, `DevDemoInventorySeeder.java`):**
  - Connected desktop CTA and `StickyMobilePurchaseBar` to a shared `handleAddToCart` guard (`addInFlightRef` + `CartProvider.isMutating`), preserving variant/customization selections and surfacing field violations or stock errors honestly.
  - Updated local-only [`DevDemoInventorySeeder.java`](file:///c:/Projects/CommerceOS/apps/backend/src/main/java/com/commerceos/inventory/internal/seed/DevDemoInventorySeeder.java) (`@Profile("local & !prod & !worker")`) to initialize opening stock (`25`) for `OPTION_COMPONENT` add-on backing variants (`KR-PATCH-STD` on `kitroom-match-patch-component`) so customized `Aero Training Knit Top + Woven Sleeve Patch` passes aggregate server stock checks (`CartAssemblyHelper.assertAggregateStockAvailable`).
- **8E.1 Visual Evidence (`docs/evidence/phase-8e/`):**
  - `8e1-kitroom-pdp-added-to-bag.png`: Verified customized Kitroom `Aero Training Knit Top` (`RASHFORD`, `Woven Sleeve Patch`, qty `2`, server-verified `₹4,496.00`) added to bag, header badge `2`, zero CSP/page errors.
  - `8e1-loomcraft-pdp-added-to-bag.png`: Verified Loomcraft `18oz Natural Loom Tote` (`HANDLOOM`, server-verified `₹1,749.00`) added independently on `loomcraft.commerceos.local`, header badge `1`, zero cross-tenant bleed.
- **Database Preservation:** Persistent Compose PostgreSQL verified at **Flyway `V061` (`61` migrations)**, **`80` `FORCE RLS` tables**, `orders: 0`, `payment_transactions: 0`, `stock_reservations: 0` (synthetic test carts recorded cleanly).
