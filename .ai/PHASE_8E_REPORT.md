# Phase 8E Report — Cart, Checkout, Order Placement, Payment Lifecycle & Closure (`8E.1`–`8E.6`)

- **Overall Checkpoint Status (`8E.1`–`8E.6`):** `8E.1` (**`15fa179`**, CI `50732319644` `5/5`), `8E.2` (**`4b84417`**, CI `50736545117` `5/5`), `8E.3` (**`13a9618`**, CI `50744770343` `5/5`), `8E.4` (**`233e3e4`**, CI `50757206098` `5/5`), `8E.5` (**`da36356`**, CI `50810178765` `5/5`), and `8E.6` (Closure Regression Verified Locally — ready for closure commit & remote CI). Phases **8F+**, **8G**, and **9+** remain explicitly deferred.
- **Starting Baseline:** Phase 8D closure commit `ef91002` (`ef91002efe2f96748433fd38cf2dc5ed36618ade`), remote CI run `50638616079` (`5/5` Passed).

---

## 1. Checkpoint Matrix (`8E.1`–`8E.6`)

| Checkpoint | Implementation | Tests & Verification | Git Commit | Remote CI Run | Status |
|---|---|---|---|---|---|
| 8E.1 | Secure guest/account cart sessions, zero-alloc SSR, BFF cart allowlist, `CartProvider` concurrency & header badge, PDP `Add to bag` + local `KR-PATCH-STD` stock seeder | Passed (`DevDemoSeedersIntegrationTest` `2/2`, `OpenApiContractSyncTest` `1/1`, Spotless & Checkstyle `0`, `pnpm openapi:check`, `pnpm test` `167/167` across `38` files [`145/145` storefront], `pnpm build` `6/6`, live `LIVE_8E1_ACCEPTANCE_OK`, `2` inspected PNGs, `V061` / `80` `FORCE RLS` / `0` orders/payments/reservations) | `15fa179` | `50732319644` (`5/5` Passed) | Closed |
| 8E.2 | Global `CartDrawer`, SSR `/cart` page (`noindex`, `no-store`), `CartItemCard` keyed by `itemId`, `CartItemConfiguration` (`Included`), `CartQuantityControl`, `CartRemoveAction`, `Clear bag` Dialog, `CartPriceSummary` | Passed (`pnpm format:check`, `pnpm typecheck` `6/6`, `pnpm lint` [`0`/`0`], `pnpm test` `170/170` across `39` files [`148/148` storefront], `pnpm build` `6/6`, live `LIVE_8E2_ACCEPTANCE_OK` across `[320..1440]`, `9` inspected PNGs, `V061` / `0` orders/payments/reservations) | `4b84417` | `50736545117` (`5/5` Passed) | Closed |
| 8E.3 | Guest-first `/checkout` SSR route, contact & India address forms (`IN`), `CartCheckoutAction` -> `/checkout`, BFF `PUT`/`DELETE /api/v1/cart/coupon`, `POST /api/v1/checkout/quote`, & minimal `GET /api/v1/account/profile` + `GET`/`POST /api/v1/account/addresses`, serviceability PIN lookup, coupon management, server quotes, quote expiry/invalidation, `QUOTE_CHANGED` prep, payment eligibility, `Phase8E4OrderSubmissionHandoff` | Passed (`pnpm format:check`, `pnpm -r peers check`, `pnpm typecheck` `6/6`, `pnpm lint` [`0`/`0`], `pnpm test` `179/179` across `41` files [`157/157` storefront across `36` files], `pnpm build` `6/6`, `pnpm openapi:check`, `pnpm audit --audit-level=high`, `LIVE_8E3_ACCEPTANCE_OK`, `11` inspected PNGs, `V061` / `61` migrations / `80` `FORCE RLS` / `0` orders/payments/reservations/redemptions) | `13a9618` | `50744770343` (`5/5` Passed) | Closed |
| 8E.4 | Transactional BFF order placement (`POST /api/v1/checkout/orders`, `Idempotency-Key` & strict field allowlist) and ownership-checked status (`GET /api/v1/checkout/orders/{orderId}/status`), `__Host-cos_guest_order`/`cos_guest_order` cookie forwarding, `order-placement.ts` state machine, ambiguous timeout recovery, `409 QUOTE_CHANGED` old-vs-new delta table + explicit acceptance, `409`/`422` form preservation, COD confirmation & Prepaid `PENDING_PAYMENT` (`Phase8E5PaymentHandoff`); payment attempts/Razorpay remain blocked `403` | Passed (`pnpm format:check`, `pnpm -r peers check`, `pnpm typecheck` `6/6`, `pnpm lint` [`0`/`0`], `pnpm test` `186/186` across `42` files [`163/163` storefront across `37` files], `pnpm build` `6/6`, `pnpm openapi:check` [`OpenApiContractSyncTest` `1/1` + `openapi-ts`], `pnpm audit --audit-level=high`, `LIVE_8E4_ACCEPTANCE_OK` on disposable PG clone + Spring Boot + Redis + Chromium across `[320..1440]`, `6` inspected PNGs, persistent PG preserved cleanly at `V061` / `61` migrations / `80` `FORCE RLS` / `0` orders/payments/reservations/redemptions) | `233e3e4` | `50757206098` (`5/5` Passed) | Closed |
| 8E.5 | Lazy nonce-aware Razorpay Standard Checkout integration, scoped `/checkout/**` CSP directives, `POST /api/v1/checkout/orders/{orderId}/payment-attempts` (`cos-pay-*` idempotency), `POST /api/v1/payments/verify`, `POST /api/v1/payments/callback/{attemptId}` (`303` canonical origin redirect validation; webhooks blocked `403`), pending UPI polling (`[2s,3s,5s,8s,10s]`, `60s` window), modal dismiss & payment failure retry without duplicate orders, SSR `/checkout/confirmation` (`noindex`, `no-store`) | Passed (`pnpm format:check`, `pnpm -r peers check`, `pnpm typecheck` `6/6`, `pnpm lint` [`0`/`0`], `pnpm test` `203/203` across `44` files [`180/180` storefront across `39` files], `pnpm build` `6/6`, `pnpm openapi:check`, `pnpm audit --audit-level=high`, `LIVE_8E5_ACCEPTANCE_OK` against disposable PG + Spring Boot API+Worker + Redis + simulated Razorpay REST API, `8` inspected PNGs, persistent PG `V061` / `61` migrations / `80` `FORCE RLS` / `0` orders/`0` payments/`0` attempts/`0` reservations/`0` redemptions; `REAL_RAZORPAY_TEST_VERIFICATION_PENDING` preserved) | `da36356` | `50810178765` (`5/5` Passed) | Closed |
| 8E.6 | Final closure regression & safety polish: `"Check or resume payment"` copy in `CheckoutPendingPaymentPoller`, `320px` wrapping (`break-words [overflow-wrap:anywhere]`) in `CheckoutConfirmationView`/`CheckoutOrderResultCard`, forged `?paymentStatus=captured` regression test, integrated `C01–C20` disposable-DB suite, GST/coupon financial reconciliation, security matrix, full backend & workspace regression, Phase 8F handoff | Passed (`mvnw clean verify` `686/686` across `127` Surefire suites, Checkstyle `0`, Spotless `878` Java / `7` format, CycloneDX BOM `184`, JAR `102,388,541` bytes; `pnpm openapi:check` [`OpenApiContractSyncTest` `1/1`], `pnpm format:check`, `pnpm -r peers check`, `pnpm typecheck` `6/6`, `pnpm lint` [`0`/`0`], `pnpm test` `204/204` across `44` files [`181/181` storefront across `39` files], `pnpm build` `6/6`, `pnpm audit --audit-level=high` [`0` high/critical; `1` low + `1` moderate]; `LIVE_8E6_ACCEPTANCE_OK`, `5` inspected PNGs, persistent PG untouched at `V061` / `61` migrations / `80` `FORCE RLS` / `orders=0`) | `3ba6955` | `50837337390` (`5/5` Passed) | Closed |

---

## 2. Existing Phase 8D Handoff & Reuse

- Reused `Phase8ECartHandoff` (`productId`, `variantId`, `quantity`, `selections`, `readiness`, `serverConfigurationHash`) in [`purchase-readiness.ts`](file:///c:/Projects/CommerceOS/apps/storefront/src/lib/storefront/purchase-readiness.ts) directly inside `ProductConfigurationShell.tsx` and `StickyMobilePurchaseBar.tsx`.
- Converted into `CartDtos.AddCartItemRequest` (`{ variantId, quantity, selections }`) via `buildAddCartItemPayload` in [`cart-contract.ts`](file:///c:/Projects/CommerceOS/apps/storefront/src/lib/cart/cart-contract.ts). Zero client prices, tax rates, tenant IDs, or credentials are sent in the request.

---

## 3. Audited Backend Cart & Checkout Contracts

| Route | Method | Request DTO | Response DTO | Auth / Session | CSRF / Origin | Version / Concurrency | Error States |
|---|---|---|---|---|---|---|---|
| `/api/v1/cart` | `GET` | — | `CartResponse` (`ETag`) | Optional `cos_shopper` or `cos_guest_cart` | None | `REPEATABLE READ` | `401`, `403`, `404` |
| `/api/v1/cart/items` | `POST` | `AddCartItemRequest` | `CartResponse` (`ETag`, `Set-Cookie`) | Initializes guest cart if absent | `Origin` + `X-CSRF-Token` | Row lock + `GREATEST(created_at, updated_at, :now)` | `400`, `401`, `403`, `409`, `422` |
| `/api/v1/cart/items/{itemId}` | `PATCH` | `UpdateCartItemQuantityRequest` | `CartResponse` (`ETag`) | Shopper or guest cookie | `Origin` + `X-CSRF-Token` | Required `If-Match: "<version>"` (`412`) | `401`, `403`, `404`, `409`, `412`, `422` |
| `/api/v1/cart/items/{itemId}` | `DELETE` | — | `CartResponse` (`ETag`) | Shopper or guest cookie | `Origin` + `X-CSRF-Token` | Optional `If-Match` | `401`, `403`, `404`, `412` |
| `/api/v1/cart` | `DELETE` | — | `CartResponse` | Shopper or guest cookie | `Origin` + `X-CSRF-Token` | Row lock | `401`, `403`, `404` |
| `/api/v1/cart/coupon` | `PUT` / `DELETE` | `ApplyCartCouponRequest` | `CartResponse` (`ETag`) | Shopper or guest cookie | `Origin` + `X-CSRF-Token` | Bumps `cart.version`; rate-limited (`15/15m`) without consuming cap | `401`, `403`, `409 COUPON_INVALID`, `422`, `429` |
| `/api/v1/storefront/serviceability` | `GET` | `?postalCode=XXXXXX` | `ServiceabilityResponse` | Public + Tenant HMAC | None | Read-only (`60/1m` rate limit) | `409`, `422`, `429` |
| `/api/v1/checkout/quote` | `POST` | `CreateCheckoutQuoteRequest` (`cartVersion`, `addressId` or `guestAddress`, `paymentMethod`) | `CheckoutQuoteResponse` (`10m` DB-clock lock) | Shopper (`addressId` required) or guest cookie (`guestAddress` required) | `Origin` + `X-CSRF-Token` | Fails `412` if `cartVersion` drifted; stores `checkout_quotes` row with HMAC integrity | `401`, `403`, `409` (not serviceable / COD disabled / custom-item COD ineligible), `412`, `422`, `429` |
| `/api/v1/account/profile` | `GET` | — | `CustomerProfileResponse` | Shopper session | None | Read-only | `401`, `403` |
| `/api/v1/account/addresses` | `GET` / `POST` | `CreateCustomerAddressRequest` | `CustomerAddressListResponse` / `CustomerAddressResponse` | Shopper session | `Origin` + `X-CSRF-Token` on `POST` | Shopper-scoped saved addresses for `addressId` lookup | `401`, `403`, `422` |
| `/api/v1/cart/merge`, `/api/v1/checkout/orders/**`, `/api/v1/payments/**`, `/api/v1/account/{orders,privacy-requests}` | Any | — | — | **Blocked (`403 PROXY_ROUTE_FORBIDDEN`)** | Default-deny BFF | Deferred to `8E.4`–`8F` | `403` |

---

## 4. Guest Cart Sessions, Authenticated Ownership & Cookie/CSRF Handling

- `GUEST_CART_COOKIE_NAMES` (`__Host-cos_guest_cart`, `cos_guest_cart`) and `SHOPPER_SESSION_COOKIE_NAMES` (`__Host-cos_shopper`, `cos_shopper`) are forwarded strictly via `APPROVED_SHOPPER_COOKIE_NAMES` in [`cookies.ts`](file:///c:/Projects/CommerceOS/apps/storefront/src/lib/security/cookies.ts).
- Set-Cookie sanitizer enforces `Path=/`, strips `Domain=`, preserves `HttpOnly` & `SameSite=Lax`, and propagates multiple headers cleanly on both `2xx` and `401` expiry cleanup.
- Zero credentials in URLs, HTML payloads, `localStorage`, or `sessionStorage`. `InMemoryCsrfManager` holds CSRF tokens strictly in JS heap memory and re-fetches cleanly on `403 CSRF_INVALID`.
- Anonymous storefront pages check cookie presence before calling `/api/v1/cart`, ensuring zero unintended empty cart allocations during public catalog browsing.

---

## 5. BFF Route & Method Policy (`proxy-policy.ts` & `bff-proxy.ts`)

- Default-deny allowlist in [`proxy-policy.ts`](file:///c:/Projects/CommerceOS/apps/storefront/src/lib/tenant/proxy-policy.ts) and [`bff-proxy.ts`](file:///c:/Projects/CommerceOS/apps/storefront/src/lib/tenant/bff-proxy.ts):
  - Rejects merchant, platform, internal, payment, webhook, `/cart/merge`, `/checkout/orders/**`, `/account/orders`, `/account/privacy-requests`, and `/account/addresses/{id}` routes with `403 PROXY_ROUTE_FORBIDDEN`.
  - Rejects unsupported methods (`405`), browser tenant override params/headers (`403`), missing/mismatched `Origin` (`403`), missing `X-CSRF-Token` (`403`), missing JSON `Content-Type` (`415`), oversized bodies (`413`), and upstream `3xx` redirects (`502`).
  - Signs every upstream hop with tenant-scoped HMAC `X-Internal-Tenant-Host`, sets `X-Forwarded-Proto`, and enforces `Cache-Control: no-store, private, max-age=0` + `Vary: Host, Cookie`.

---

## 6. Cart State, Concurrency, Drawer & Full `/cart` Page

- **Single Snapshot Architecture ([`CartProvider.tsx`](file:///c:/Projects/CommerceOS/apps/storefront/src/components/cart/CartProvider.tsx)):** Shared across `StorefrontCartIndicator`, PDP purchase shell, `CartDrawer`, `/cart`, and `/checkout`. Out-of-order responses are ignored (`snapshotSeqRef`); peer browser tabs synchronize via non-sensitive `BroadcastChannel` invalidation signals (`senderId`-fenced) followed by server reconciliation.
- **Duplicate Action & Conflict Protection:** Desktop and mobile PDP CTAs share `addInFlightRef` + `CartProvider.isMutating`, preventing duplicate double-click submissions. `CartQuantityControl` resets unaccepted draft input back to authoritative `item.quantity`. Ambiguous network failures or `412 PRECONDITION_FAILED` trigger authoritative `GET /api/v1/cart` reconciliation rather than unsafe blind `POST` retries.
- **Line Identity & Rendering:** Distinct configurations of the same SKU remain distinct server `itemId` lines (`variantId` + `configurationHash`); `CartItemCard` keys strictly on `itemId` and displays wrapped plain-text customizations (`OPTION_COMPONENT` normalized as `Included`) alongside verified MinIO media thumbnails (`cart-media-server.ts` / `cart-media.ts`).

---

## 7. Guest-First Checkout, Validation & Input Preservation (`/checkout`)

- **SSR & Ownership Continuity ([`app/checkout/page.tsx`](file:///c:/Projects/CommerceOS/apps/storefront/src/app/checkout/page.tsx), [`checkout-server.ts`](file:///c:/Projects/CommerceOS/apps/storefront/src/lib/checkout/checkout-server.ts)):**
  - `force-dynamic`, `noindex, nofollow`, `Cache-Control: no-store`.
  - Guest shoppers enter checkout immediately with zero forced login/registration.
  - Already-authenticated shoppers receive server-side prefilled contact details (`GET /api/v1/account/profile`) and saved Indian delivery addresses (`GET /api/v1/account/addresses`), selecting an owned `addressId` or creating a new delivery address (`POST /api/v1/account/addresses`) transparently so `CheckoutQuoteService` receives the backend-required `addressId` (while `guestAddress` is sent strictly for guests).
- **Contact & Delivery Address Validation ([`checkout-validation.ts`](file:///c:/Projects/CommerceOS/apps/storefront/src/lib/checkout/checkout-validation.ts)):**
  - Matches `CustomerInputPolicy.java`: recipient name (`1..120`), email (`<= 320`), 10-digit Indian mobile (`^[6-9][0-9]{9}$` normalizing `+91`/`91`/`0` prefixes), address line 1 (`1..200`), optional line 2 (`<= 200`), city (`<= 80`), India states/UTs (`Select` over `VALID_INDIA_STATE_CODES`), 6-digit Indian PIN (`^[1-9][0-9]{5}$`), and country `IN`, rejecting control/BiDi codepoints and Zod `jitless` CSP-compatible schemas.
- **Input Preservation (`409` / `422` / Coupon / Outage):** Form state (`contact`, `address`, `paymentMethod`) is never wiped on validation failures, coupon rejection (`409 COUPON_INVALID`), store/zone COD conflicts (`409`), `412 PRECONDITION_FAILED`, or network outages; backend JSON-Pointer violations map directly onto fields alongside `CheckoutValidationSummary`.

---

## 8. Shipping, Coupons, Quotations, Expiry, Invalidation & Payment Eligibility

- **Shipping & Serviceability (`CheckoutShippingSection.tsx`):**
  - Uses real debounced (`250ms`, `AbortController`-fenced, sequence-guarded) `GET /api/v1/storefront/serviceability?postalCode=XXXXXX` queries plus explicit re-check control. Distinguishes serviceable (`560001` COD+Prepaid, `400001` Prepaid-only, Loomcraft `302001`), non-serviceable (`700001`), invalid PIN, and service outage without fabricating courier dates or shipping fees. Authoritative shipping rates and discounts come directly from `CheckoutQuoteResponse`.
- **Coupons (`CheckoutCouponSection.tsx`):**
  - Uppercase normalization (`^[A-Z0-9][A-Z0-9_-]{2,31}$`), `PUT /api/v1/cart/coupon` and `DELETE /api/v1/cart/coupon` through `CartProvider` (updating authoritative `cart.version`), surfacing `409 COUPON_INVALID` / `429` inline while preserving contact/address inputs and consuming zero usage counters prior to order placement.
- **Authoritative Quotes, Expiry & Invalidation (`CheckoutQuoteStatus.tsx`, `CheckoutOrderSummary.tsx`, [`checkout-readiness.ts`](file:///c:/Projects/CommerceOS/apps/storefront/src/lib/checkout/checkout-readiness.ts)):**
  - `computeQuoteInputFingerprint(...)` binds `(cartId, cartVersion, appliedCouponCode, authMode, addressId, contact, address, paymentMethod)`. Any modification transitions active quotes to `QUOTE_INVALIDATED` until refreshed.
  - Server `expiresAt` (`10m` DB-clock lifetime) drives `QUOTE_EXPIRED` recovery (`Refresh quote` CTA).
  - Financial breakdown displays strictly authoritative minor-unit INR amounts from `CheckoutQuoteResponse` (`merchandiseSubtotal`, `merchandiseDiscount`, `shippingBeforeDiscount`/`shippingDiscount`/`shippingPayable`, `codPayable`, `totalTaxableAmount`, `gstBreakdown` [`CGST`/`SGST`/`UTGST`/`IGST` + supply/inclusive metadata], `totalGst`, `grandTotalPayable`). `detectQuoteFinancialDelta(...)` surfaces a comparison banner (`previousGrandTotalMinor` vs `nextGrandTotalMinor`) whenever refreshed quote amounts differ, preparing `QUOTE_CHANGED` UX for `8E.4`.
- **Payment Method Eligibility (`CheckoutPaymentOptions.tsx`):**
  - Radio selection between Online Prepaid (deferred Razorpay modal in `8E.5`, zero Razorpay scripts loaded) and Cash on Delivery (COD disabled with explanation on prepaid-only PINs like `400001`; zone-eligible `560001`/`302001` accurately surface backend `409` if store-level `tenant_settings.cod_enabled = false`, keeping inputs intact).

---

## 9. Phase 8E.4 Typed Order-Submission Handoff (`Phase8E4OrderSubmissionHandoff`)

Defined in [`checkout-contract.ts`](file:///c:/Projects/CommerceOS/apps/storefront/src/lib/checkout/checkout-contract.ts) and assembled exclusively when `evaluateCheckoutReadiness(...)` reaches `READY_FOR_ORDER_SUBMISSION`:

```typescript
{
  quoteId: string;
  cartId: string;
  cartVersion: number;
  createdAt: string;
  expiresAt: string;
  paymentMethod: "PREPAID" | "COD";
  placeOrderRequest: {
    quoteId: string;
    contactEmail?: string;
    contactPhone?: string;
    paymentMethod?: "PREPAID" | "COD";
  };
  expectedGrandTotal: { amountMinor: number; currency: "INR" };
  deliverySummary: { recipientName, phone, line1, city, stateCode, postalCode };
}
```

- **Phase 8E.4 Integration Contract:** Phase `8E.4` will authorize `POST /api/v1/checkout/orders` and `GET /api/v1/checkout/orders/{orderId}/status` in `proxy-policy.ts`, generate a stable operation-scoped `Idempotency-Key` header per submission attempt (reused across ambiguous retries, rotated when cart/quote changes), submit strictly `handoff.placeOrderRequest`, compare `expectedGrandTotal` against server response on `409 QUOTE_CHANGED` delta acknowledgement, and NEVER pass client prices, HMAC signatures, tenant IDs, or guest tokens.
- In `8E.3`, the boundary renders a clearly disabled `"Place order enabled in Phase 8E.4"` control with zero order or payment execution.

---

## 10. Golden Acceptance Journeys A–AD Verification Matrix

| Journey | Invariant | Status | Actual Evidence |
|---|---|---|---|
| A | Anonymous browsing does not create unintended carts | PASS | `cart-session-server.test.ts` + `verify-8e3.mjs`: `/` returned `200` with unchanged `carts` table count |
| B | Guest adds valid product to cart | PASS | `LIVE_8E1_ACCEPTANCE_OK` & `cart-mutations-ui.test.tsx`: `POST /api/v1/cart/items` `200 OK` |
| C | Guest cart survives refresh | PASS | `LIVE_8E1_ACCEPTANCE_OK` + `8E.3` reload preserving `cos_guest_cart` across `/products` -> `/cart` -> `/checkout` |
| D | Authenticated shopper accesses correct cart | PASS | `LIVE_8E1_ACCEPTANCE_OK` & `verify-8e3.mjs` verified synthetic `Vikram Checkout` session & cart continuity |
| E | Customized product added correctly | PASS | `SHARMA` + `Woven Sleeve Patch` added (`₹2,248.00` verified subtotal) in `verify-8e3.mjs` & `cart-drawer-and-page.test.tsx` |
| F | Distinct custom configurations retain distinct backend identities | PASS | `LIVE_8E2_ACCEPTANCE_OK`: 2 distinct `data-item-id` cards for plain & customized `Aero Training Knit Top` |
| G | Duplicate Add to Cart actions do not duplicate items | PASS | `LIVE_8E1_ACCEPTANCE_OK` (`1` `POST` on `dblclick`) & `cart-mutations-ui.test.tsx` |
| H | Ambiguous cart mutation reconciled safely | PASS | `cart-mutations-ui.test.tsx`: ambiguous network failure reconciles via `GET /api/v1/cart` without blind `POST` retry |
| I | Cart drawer reflects actual cart state | PASS | `8e2-kitroom-cart-drawer-desktop.png`, `8e2-cart-drawer-mobile-360.png`, `cart-drawer-and-page.test.tsx` |
| J | Full `/cart` page reflects same authoritative state | PASS | `8e2-cart-page-desktop-1440.png` & `CartProvider` shared snapshot |
| K | Quantity changes update correct cart item | PASS | `cart-drawer-and-page.test.tsx` & `LIVE_8E2_ACCEPTANCE_OK` (`If-Match: "<version>"`) |
| L | Removal updates item list and cart count | PASS | `cart-drawer-and-page.test.tsx` & `verify-8e3.mjs` Clear bag Dialog verified |
| M | Unavailable items and stock errors handled | PASS | `cart-drawer-and-page.test.tsx` + `CheckoutPageView` blocks checkout on unavailable cart lines (`8e2-cart-unavailable-item.png`) |
| N | Guest-first checkout works without registration | PASS | `verify-8e3.mjs` completed Kitroom & Loomcraft guest checkouts without login (`8e3-checkout-ready-summary.png`) |
| O | Authenticated checkout maintains shopper ownership | PASS | `verify-8e3.mjs` logged in synthetic shopper, prefilled profile, saved address & obtained `addressId` quote; `checkout-page-ui.test.tsx` |
| P | Contact and address validation works | PASS | `checkout-validation-and-state.test.ts` + `8e3-address-validation.png` (phone/PIN/email/state validation) |
| Q | Inputs survive HTTP `409` and `422` | PASS | `verify-8e3.mjs` (`409 COUPON_INVALID`, `409` COD disabled) & `checkout-page-ui.test.tsx` (`422 /guestAddress/line1`) preserved all inputs |
| R | Actual shipping options & serviceability rendered | PASS | `560001` & `302001` serviceable + `₹60.00` (`560001` flat zone rate) from real `ShippingZone` rules (`8e3-shipping-options.png`) |
| S | Invalid destination handled correctly | PASS | `700001` returned `serviceable: false`, blocking quote calculation (`verify-8e3.mjs` + `checkout-page-ui.test.tsx`) |
| T | Coupon apply/removal uses authoritative discounts | PASS | `KIT10` (`-₹224.80`, `10%` of `₹2,248.00`) evaluated by backend (`8e3-coupon-applied.png`); `BADCODE` rejected `409` (`8e3-coupon-rejected.png`) |
| U | Authoritative quote matches financial breakdown | PASS | Server quote `₹2,248.00 - ₹224.80 + ₹60.00 = ₹2,083.20` rendered identically in `Order summary` (`8e3-checkout-ready-summary.png`) |
| V | Cart/address/coupon/payment changes invalidate stale quotes | PASS | Switching payment/inputs marked quote `QUOTE_INVALIDATED` until refreshed (`8e3-cod-eligible-quote.png` + `checkout-page-ui.test.tsx`) |
| W | Quote expiration & refresh work | PASS | Playwright clock +11m triggered `QUOTE_EXPIRED` (`8e3-quote-expired-recovery.png`); `Refresh quote` returned fresh quote `c47ad2f4-...` |
| X | COD and prepaid eligibility accurately represented | PASS | `400001` disabled COD (`8e3-prepaid-only-destination.png`); `560001`/`302001` showed zone COD eligibility & honestly surfaced demo DB `tenant_settings.cod_enabled=false` (`409`) |
| Y | Cross-tenant cart and quote access rejected | PASS | Clean Loomcraft context had independent empty checkout; BFF rejects tenant overrides & cross-tenant cookies (`bff-security.test.ts` + `verify-8e3.mjs`) |
| Z | CSRF and origin protection remain effective | PASS | `bff-security.test.ts` & `auth-session.test.ts` reject missing CSRF, bad `Origin`, bad `If-Match`, & unapproved routes |
| AA | Mobile cart and checkout have zero horizontal overflow | PASS | `assertZeroOverflow([320, 360, 390, 768, 1024, 1440])` passed (`8e3-checkout-mobile-360.png`, `8e3-checkout-mobile-320.png`) |
| AB | Strict CSP remains enforced | PASS | Zero `securitypolicyviolation` events & Zod `jitless` active; zero Razorpay or inline `<script>` violations |
| AC | Checkout-ready handoff is valid for `8E.4` | PASS | `checkout-validation-and-state.test.ts` + `data-checkout-ready="true"` in `8e3-checkout-ready-summary.png` |
| AD | No premature order, payment or reservation side effects | PASS | Post-verification PostgreSQL: `orders=0`, `payment_transactions=0`, `stock_reservations=0`, `coupon_redemptions=0`; `/api/v1/checkout/orders` -> `403` |

---

## 11. Visual Evidence (`docs/evidence/phase-8e/8e3-*.png`) & Defect Fixes

- Captured & visually inspected all `11` required `8E.3` screenshots (`1440px`, `360px`, `320px`):
  - `8e3-checkout-desktop-1440.png`
  - `8e3-checkout-mobile-360.png`
  - `8e3-checkout-mobile-320.png`
  - `8e3-address-validation.png`
  - `8e3-shipping-options.png`
  - `8e3-coupon-applied.png`
  - `8e3-coupon-rejected.png`
  - `8e3-prepaid-only-destination.png`
  - `8e3-cod-eligible-quote.png`
  - `8e3-quote-expired-recovery.png`
  - `8e3-checkout-ready-summary.png`
- **Defects Identified & Remediated During Visual/Runtime Inspection:**
  1. Nested `<PriceDisplay>` (`<div>`) inside `<Text>` (`<p>`) / `<label>` triggered React HTML nesting warnings — replaced inline prose currency displays with `formatMinorCurrency(..., "INR")` in `CheckoutCouponSection`, `CheckoutPaymentOptions`, and `CheckoutQuoteStatus`.
  2. `clientErrorMessages` in `CheckoutForm` lingered after correcting invalid fields — cleared `clientErrorMessages` inside `handleContactChange`, `handleAddressChange`, and `handleSelectSavedAddress`.
  3. Removed literal markdown backticks in `CheckoutAddressSection` copy (`India delivery addresses (IN).`).
  4. Verified persistent local fixture semantics honestly: zones `560001` & `302001` advertise zone `codAvailable=true`, while persistent demo DB `tenant_settings.cod_enabled=false` triggers `409 Cash on Delivery is disabled for this store.` on `COD` quotes without losing customer form state.

---

## 12. Consolidated Verification, Database Preservation & Deferred Gates

- **Workspace & Contract Gates (`8E.3`):**
  - `pnpm format:check` -> Passed (`All matched files use Prettier code style!`)
  - `pnpm -r peers check` -> Passed
  - `pnpm -r typecheck` (`6/6`) -> Passed
  - `pnpm lint` -> Passed (`0` errors, `0` warnings)
  - `pnpm -r test` -> **`179/179` passed across `41` files**:
    - `@commerceos/api-client`: `7/7` (`1` file)
    - `@commerceos/validation`: `7/7` (`1` file)
    - `@commerceos/ui`: `5/5` (`1` file)
    - `platform-admin`: `1/1` (`1` file)
    - `merchant-dashboard`: `2/2` (`1` file)
    - `@commerceos/storefront`: `157/157` (`36` files)
  - `pnpm -r build` (`6/6`) -> Passed (includes `ƒ /`, `ƒ /cart`, `ƒ /checkout`, `ƒ /api/[...path]`)
  - `pnpm openapi:check` -> Passed (`OpenApiContractSyncTest` `1/1`, `@hey-api/openapi-ts` zero drift)
  - `pnpm audit --audit-level=high` -> `0` high/critical vulnerabilities (`1` low + `1` moderate transitive advisories retained)
  - `git diff --check` -> Passed
- **Database Preservation:**
  - Flyway `V061` (`61` successful migrations), `80` `FORCE RLS` tables preserved.
  - Historical external backups preserved (`C:\Projects\commerceos-backups\commerceos-pre-7d6-v055-20261216.sql` [`1,001,642` bytes], `commerceos-pre-7e6-v059-20261217.sql` [`537,525` bytes]).
  - Side-effect verification: `orders = 0`, `payment_transactions = 0`, `stock_reservations = 0`, `coupon_redemptions = 0`; synthetic `KIT10`/`LOOM10` coupons archived (`ARCHIVED`) on cleanup.
- **Deferred Scope & Open Gates:**
  - `8E.4` (Order placement + `Idempotency-Key` + `QUOTE_CHANGED` order-submission delta ack + inventory/coupon reservation), `8E.5` (Razorpay checkout + payment verification + order confirmation), `8E.6`, and `8F`–`8G` remain deferred.
  - Open gates retained: `REAL_RAZORPAY_TEST_VERIFICATION_PENDING`, `REAL_SHIPROCKET_VERIFICATION_PENDING`, `REAL_NOTIFICATION_SENDER_VERIFICATION_PENDING`, `MAIN_PROTECTED=False`, `R-02`–`R-05`, `R-07`, plus `tenant_settings.cod_enabled=false` on the default local demo provisioning until a merchant explicitly enables storewide COD.


---

## 13. Checkpoint 8E.4 — Transactional Order Placement, COD, Idempotency & QUOTE_CHANGED Recovery

### 13.1 Audited 8E.4 Contract Matrix

| Route | Method | Required Headers | Request Body | Response (`no-store`) | Session & Security | Expected Statuses |
|---|---|---|---|---|---|---|
| `/api/v1/checkout/orders` | `POST` | `Origin`, `X-CSRF-Token`, `Idempotency-Key` (`^[\x21-\x7E]{1,128}$`), `Content-Type: application/json` | `PlaceOrderRequest` strict allowlist: `{ quoteId, contactEmail?, contactPhone?, paymentMethod? }` (`<= 4,096` bytes) | `OrderPlacementResponse` + sanitized `Location: /api/v1/checkout/orders/{orderId}/status` + `Set-Cookie: __Host-cos_guest_order`/`cos_guest_order` & guest cart clearance | Approved shopper or guest cart cookie (`cookies.ts`), BFF rejects unexpected keys (`400`) & spoofed tenant headers (`403`) | `201` (or `200`/`201` replay), `400`, `401`, `403`, `404`, `409` (`QUOTE_CHANGED`, `QUOTE_EXPIRED`, stock/coupon/concurrency conflict), `412`, `422`, `429` |
| `/api/v1/checkout/orders/{orderId}/status` | `GET` | — | — | `OrderPlacementResponse` | Authenticated customer (`customerId`) OR HMAC-verified guest order cookie (`cos_guest_order`); invalid UUID -> `400` | `200`, `400`, `401`, `403`, `404` |
| `/api/v1/checkout/orders/{orderId}/payment-attempts`, `/api/v1/payments/**` | Any | — | — | **Blocked (`403 PROXY_ROUTE_FORBIDDEN`)** | Default-deny BFF boundary until `8E.5` | `403` |

### 13.2 Order Submission Architecture, Files & Responsibilities

- **`packages/api-client/src/index.ts`**: Re-exported `OrderPlacementResponse`, `OrderSummaryLineView`, `OrderSummaryAddonView`, `PlaceOrderData`, `GetOrderStatusData`, plus `IDEMPOTENCY_KEY_HEADER_NAME` and validated `idempotencyKey` option on `createCredentialedRequestInit`.
- **`apps/storefront/src/lib/security/` (`cookies.ts`, `headers.ts`) & `apps/storefront/src/lib/tenant/` (`proxy-policy.ts`, `bff-proxy.ts`)**: Added `GUEST_ORDER_COOKIE_NAMES` (`__Host-cos_guest_order`, `cos_guest_order`) to `APPROVED_SHOPPER_COOKIE_NAMES`, validated single-header `Idempotency-Key`, allowed strictly `POST /api/v1/checkout/orders` (`checkoutOrderMutation`) and `GET /api/v1/checkout/orders/{uuid}/status` (`checkoutOrderRead`) while keeping payment-attempt/callback/webhook/merchant/platform routes `403` blocked.
- **`apps/storefront/src/lib/checkout/order-placement.ts`**: Implemented typed `OrderSubmissionState` (`IDLE`, `READY`, `SUBMITTING`, `QUOTE_CHANGED`, `REVALIDATION_REQUIRED`, `OUTCOME_UNKNOWN`, `ORDER_CREATED`, `RECOVERABLE_ERROR`, `TERMINAL_ERROR`), canonical payload signature `computeOrderAttemptSignature(...)`, and operation-scoped `acquireOrderPlacementAttempt(...)`.
  - **Idempotency Guarantees & Limitations:** Same logical submission reuses the exact same `Idempotency-Key` across transport timeouts, lost responses, and explicit retry; an unresolved `AMBIGUOUS` timeout refuses silent key rotation even if the shopper edits form inputs, forcing safe replay (`Verify order status (safe retry)`) or explicit abandonment first. Distinct parallel browser tabs mint separate keys unless authenticated shopper submits the same `quoteId` (where backend `uk_orders_tenant_quote` blocks duplicate order creation for that quote).
- **`apps/storefront/src/lib/checkout/` (`checkout-client.ts`, `checkout-errors.ts`, `checkout-contract.ts`)**: Added `placeOrder` & `getOrderStatus`, `classifyOrderPlacementError` (`REJECTED_BEFORE_ORDER` vs `OUTCOME_UNKNOWN`), full `QuoteDeltaRow` breakdown in `detectQuoteFinancialDelta`, and **`Phase8E5PaymentHandoff`** (`orderId`, `orderNumber`, `ownershipType`, `paymentMethod`, `status`, `currency`, `grandTotalMinor`, `codCollectionStatus`, `placedAt`, `reservationExpiresAt`, `idempotentReplay`).
- **Checkout UI (`CheckoutQuoteStatus.tsx`, `CheckoutOrderSubmissionSection.tsx`, `CheckoutOrderResultCard.tsx`, `CheckoutForm.tsx`, `CheckoutPageView.tsx`)**:
  - Synchronous `orderSubmitInFlightRef` + form `onSubmit` prevention fence double-clicks and Enter-key resubmission.
  - On `409 QUOTE_CHANGED`, preserves all entered contact/address/payment values, fetches a fresh quote, renders a minor-unit old-vs-updated financial delta table (`quote-delta-comparison-table`), and disables submission until the shopper clicks `Accept updated quote` (never auto-submitting; invalidated if any input is edited).
  - COD places atomic `CONFIRMED` order (`codCollectionStatus = DUE`) with `0` Razorpay scripts or payment records; Prepaid places atomic `PENDING_PAYMENT` order exposing `Phase8E5PaymentHandoff` cleanly even after converted cart updates the header bag badge to `0`.
  - Preserves entered contact/address fields when mid-checkout stock conflicts (`409`) mark cart lines unavailable (`CheckoutPageView.tsx`).
- **Backend Modifications:** None required; zero backend production files modified (`0` new migrations).

### 13.3 Golden Acceptance Journeys `AE–AL` & Database Preservation (`LIVE_8E4_ACCEPTANCE_OK`)

| Journey | Scenario Verified (Disposable PG Clone + Spring Boot + Redis + Production Next.js + Chromium) | Result |
|---|---|---|
| `AE` | Anon browse allocates `0` carts; BFF rejects missing CSRF (`403`), missing `Idempotency-Key` (`422`), spoofed `grandTotalPaise` (`400`), wrong methods (`405`), bad UUID (`400`), and blocks `8E.5` payment-attempts & `/payments/verify` (`403`) | PASS |
| `AF` | Guest COD order (`endurance-merino-crew-pair`, `KIT10`, `560001`, `₹50.00` COD fee): double-click submitted `1` POST, created `CONFIRMED` `COD` order (`GUEST`, `DUE`), allocated reservation, redeemed coupon, cleared header bag, zero horizontal overflow across `[320..1440]` (`8e4-cod-checkout-desktop.png`, `8e4-cod-checkout-mobile.png`) | PASS |
| `AG` | Isolated COD fixtures: `400001` prepaid-only disables COD; customized `aero-training-knit-top` rejected on `allowCustomItems: false` and accepted on `allowCustomItems: true`; Loomcraft (`cod_enabled: false`) rejects COD while creating `PREPAID` `PENDING_PAYMENT` order | PASS |
| `AH` | Real variant price bump mid-checkout triggers `409 QUOTE_CHANGED` -> preserves `Rohan Mehta` form inputs -> displays old-vs-new delta table -> blocks submit until `Accept updated quote` (`8e4-quote-changed.png`, `8e4-quote-acknowledged.png`) -> places `PREPAID` order (`Phase8E5PaymentHandoff`) | PASS |
| `AI` | Dropped HTTP response after real DB commit transitions to `OUTCOME_UNKNOWN` (`8e4-order-submission-recovery.png`); editing name does not mint new key; `Verify order status (safe retry)` reuses exact `Idempotency-Key`, recovers `idempotentReplay: true` + `cos_guest_order` cookie with `1` order row total | PASS |
| `AJ` | Stock depletion `409` conflict preserves typed inputs & recovers cleanly after restock + bag/quote refresh (`8e4-stock-conflict-recovery.png`) | PASS |
| `AK` | Authenticated synthetic shopper places COD order (`CONFIRMED\|COD`, non-null `customer_id`, `DUE` collection) | PASS |
| `AL` | `GET /api/v1/checkout/orders/{orderId}/status` returns `200` for owner guest context, `404` across tenant (`loomcraft`), and `401` for anonymous session | PASS |

- **8E.4 Test Coverage:**
  - `@commerceos/api-client`: `api-client.test.ts` (`8/8`, includes `Idempotency-Key` header validation).
  - `@commerceos/storefront`: `auth-session.test.ts` (`8/8`), `bff-security.test.ts` (`12/12`, includes `8E.4` order/status security), `checkout-page-ui.test.tsx` (`4/4`), **`checkout-order-placement.test.tsx`** (`5/5`: key reuse/ambiguous freeze, guest COD + double-click + empty converted cart, `409 QUOTE_CHANGED` acknowledgement + non-auto-submit + `Phase8E5PaymentHandoff`, timeout replay recovery, `409`/`422` form preservation).
  - Workspace total after final edit: **`186/186` Vitest (`42` files; `163/163` storefront across `37` files)**, `6/6` builds, `OpenApiContractSyncTest` `1/1`, `0` high/critical npm advisories.
- **Persistent Database Preservation:**
  - Executed all destructive 8E.4 order, price-bump, and stock-depletion tests exclusively inside disposable container `cos-verify-8e4-pg` (dropped cleanly on exit) with Redis DB `5`.
  - Verified persistent Compose PostgreSQL remained untouched: `Flyway V061` (`61` migrations), **`80` `FORCE RLS` tables**, `orders = 0`, `payment_transactions = 0`, `stock_reservations = 0`, `coupon_redemptions = 0`, `tenant_settings.cod_enabled = false`, and both historical backups preserved.
- **Phase 8E.5 Handoff:** Consumes `Phase8E5PaymentHandoff` (`orderId`, `paymentMethod`, `status: "PENDING_PAYMENT"`, `grandTotalMinor`) cleanly into Razorpay Standard Checkout (`POST /api/v1/checkout/orders/{orderId}/payment-attempts`, `POST /api/v1/payments/verify`, `303` callback `/api/v1/payments/callback/{attemptId}`, UPI status polling, and SSR `/checkout/confirmation`).

---

## 14. Checkpoint 8E.5 — Razorpay Payment Lifecycle, Callback, Polling & Order Confirmation

### 14.1 Audited 8E.5 Payment Contract Matrix

| Route | Method | Required Headers | Request Body / Format | Response (`no-store`) | Session & Security Policy | Expected Statuses |
|---|---|---|---|---|---|---|
| `/api/v1/checkout/orders/{orderId}/payment-attempts` | `POST` | `Origin`, `X-CSRF-Token`, `Idempotency-Key` (`^[\x21-\x7E]{1,128}$`), JSON `Content-Type` | Strict allowlist `{ checkoutChannel?: "RAZORPAY_HOSTED" }` (`<= 4,096` bytes); invalid UUID -> `400 INVALID_ORDER_ID` | `PaymentAttemptResponse` (`attemptId`, `providerOrderId`, `publicKeyId`, `expectedAmountPaise`, `currency`, `state`, `reusedExistingAttempt`, `idempotentReplay`) | Approved shopper/guest cookie (`cos_shopper`/`cos_guest_order`); tenant HMAC `X-Internal-Tenant-Host`; `keySecret` & `webhookSecret` never returned | `200`, `201`, `400`, `401`, `403`, `404`, `409`, `422`, `429` |
| `/api/v1/payments/verify` | `POST` | `Origin`, `X-CSRF-Token`, `Content-Type: application/json` | `VerifyPaymentRequest`: strict allowlist `{ attemptId, razorpayOrderId, razorpayPaymentId, razorpaySignature }` (`64`-char hex) | `PaymentVerificationResponse` (`state`: `CAPTURED` \| `AUTHORIZED` \| `FAILED`, `paymentCaptured`, `orderConfirmedByVerification`) | Approved shopper/guest cookie; server verifies Razorpay HMAC-SHA256 + `GET /v1/payments/{id}` before mutating order | `200`, `400`, `401`, `403`, `404`, `409`, `422`, `429` |
| `/api/v1/payments/callback/{attemptId}` | `POST` | `Content-Type: application/x-www-form-urlencoded` | Form fields posted by Razorpay hosted modal; invalid UUID -> `400 INVALID_PAYMENT_ATTEMPT_ID` | HTTP `303 See Other` ONLY when `sanitizePaymentCallbackRedirectLocation` validates `origin === expectedOrigin`, `pathname === "/checkout/confirmation"`, and strict UUID + `{captured,authorized,failed}` query params (else `502 UNSAFE_UPSTREAM_REDIRECT`); `422` verification failures pass through as JSON without redirect | External form-POST CSRF exemption preserved **without** opening CSRF bypass on browser JSON routes; rejects spoofed `X-Tenant-Id` (`403`) & resolves tenant solely via HMAC `X-Internal-Tenant-Host` | `303`, `400`, `403`, `404`, `409`, `422`, `429`, `502` |
| `/api/v1/webhooks/commerce-payments/**` | Any | — | — | **Blocked (`403 PROXY_ROUTE_FORBIDDEN`)** | External provider webhooks never traverse the browser BFF | `403` |

### 14.2 Razorpay SDK Integration, Payment Idempotency, Callback, Polling & Confirmation Architecture

- **`packages/api-client/src/index.ts`**: Re-exported `InitiatePaymentRequest`, `PaymentAttemptResponse`, `PaymentVerificationResponse`, and `VerifyPaymentRequest`.
- **Route-Scoped Payment CSP (`csp.ts` & `proxy.ts`)**: Added optional `allowRazorpayCheckout?: boolean` (default `false`), enabled **strictly** on `/checkout` and `/checkout/**`. Normal storefront routes (`/`, `/products`, `/collections`, `/cart`, etc.) emit zero Razorpay origins. On checkout routes, adds strictly `https://checkout.razorpay.com` (`script-src`), `'self' https://api.razorpay.com https://checkout.razorpay.com` (`frame-src`), `https://api.razorpay.com https://lumberjack.razorpay.com https://checkout.razorpay.com` (`connect-src`), `https://cdn.razorpay.com https://checkout.razorpay.com` (`img-src`), and `https://api.razorpay.com` (`form-action`), preserving nonce-based `'strict-dynamic'` without wildcards, `unsafe-inline`, or `unsafe-eval`.
- **Payment Lifecycle & Idempotency Modules (`apps/storefront/src/lib/checkout/`)**:
  - `razorpay-sdk.ts`: Lazy singleton loader attaching `<script src="https://checkout.razorpay.com/v1/checkout.js" nonce="..." data-cos-razorpay-sdk="true">` ONLY when opening checkout payment; deduplicates concurrent calls and clears failed state so retries reload cleanly.
  - `payment-idempotency.ts`: Allocates `cos-pay-*` keys strictly separate from `cos-order-*`; preserves identical `Idempotency-Key` across ambiguous network timeouts (`AMBIGUOUS`) and unresolved retries, rotating (`forceNewAttempt: true`) only after backend/gateway failure requires a fresh attempt on the **same `orderId`**.
  - `payment-contract.ts` & `payment-polling.ts`: Defines `PaymentLifecycleState` (`READY_TO_PAY`, `LOADING_SDK`, `INITIATING_PAYMENT`, `MODAL_OPEN`, `VERIFYING_PAYMENT`, `PAYMENT_PENDING_CONFIRMATION`, `PAYMENT_CONFIRMED`, `MODAL_DISMISSED`, `PAYMENT_FAILED`, `OUTCOME_UNKNOWN`, `ORDER_TERMINAL`), `PAYMENT_POLL_BACKOFF_MS = [2000, 3000, 5000, 8000, 10000]` up to `DEFAULT_PAYMENT_POLL_MAX_DURATION_MS = 60000`, and terminal/confirmed status helpers.
  - `checkout-client.ts`, `checkout-errors.ts` & `checkout-server.ts`: Added `initiatePaymentAttempt`, `verifyPayment`, `classifyPaymentError`, and SSR `resolveSsrOrderConfirmationStatus` (validating UUID format, requiring `cos_shopper` or `cos_guest_order` cookie before HMAC-signed `GET /api/v1/checkout/orders/{orderId}/status`, mapping `401 -> UNAUTHORIZED`, `403/404 -> NOT_FOUND_OR_FORBIDDEN`, `5xx -> UNAVAILABLE`).
- **Checkout & Confirmation UI (`apps/storefront/src/components/checkout/` & `apps/storefront/src/app/checkout/confirmation/page.tsx`)**:
  - `CheckoutPrepaidPaymentPanel.tsx`: Synchronous `operationLockRef` + `modalOpenRef` fence preventing duplicate payment initiation or modal opens; handles `MODAL_DISMISSED` without marking failed, sanitizes gateway `payment.failed` messages against secret substrings, routes `CAPTURED` -> `/checkout/confirmation?...&paymentStatus=captured` and `AUTHORIZED` -> `PAYMENT_PENDING_CONFIRMATION` (`?paymentStatus=authorized`), and supports retrying on the same `orderId` with zero duplicate orders.
  - `CheckoutPendingPaymentPoller.tsx`: Displays `"We're confirming your payment"`, runs single-loop `AbortController`-managed polling with backoff, respects `document.visibilityState`, `online`/`offline`, and `Retry-After` headers, stops cleanly on confirmed/terminal state, and retains non-failed unresolved `"Payment confirmation is still in progress"` recovery (`Check payment status now` / `Continue waiting automatically` / `Retry payment method`) on `60s` timeout.
  - `CheckoutConfirmationView.tsx` & `/checkout/confirmation/page.tsx` (`force-dynamic`, `noindex, nofollow`): Authoritative SSR-verified confirmation rendering all six outcome states (COD accepted with `DUE` fee breakdown and zero Razorpay UI, Prepaid confirmed, Pending UPI poller, Recoverable payment failure retry, Expired/cancelled terminal order, and non-disclosing Unauthorized/Cross-session error state without leaking order numbers or PII).
- **Backend Modifications:** None required; zero backend production files modified (`0` new migrations).

### 14.3 Live Acceptance (`LIVE_8E5_ACCEPTANCE_OK`), Test Coverage, Visual Evidence & External Boundaries

- **Real Integration Execution Architecture:** Executed against cloned disposable PostgreSQL container `cos-verify-8e5-pg` (dropped on exit) + Redis DB `6` + live Spring Boot `local` API + separate `local,worker` scheduler (`--commerceos.payments.reconciliation.enabled=true`, `--commerceos.payments.reconciliation.poll-delay-ms=500`) + real `RazorpayPaymentProviderAdapter` pointing to local simulated Razorpay REST API (`127.0.0.1:18099`, `--commerceos.payments.razorpay.allow-custom-base-url=true`) + production Next.js + Playwright Chromium with synthetic encrypted `LIVE` `payment_connections` rows (`PaymentEnvelopeCryptoService` AES-256-GCM DEK/KEK format) and route-intercepted `https://checkout.razorpay.com/v1/checkout.js`.
- **Verified Live Scenarios (`22/22` Section 23 flows PASS):**
  1. BFF webhook block (`POST /api/v1/webhooks/commerce-payments/** -> 403`), non-checkout CSP omits `razorpay.com`, checkout CSP includes exact Razorpay directives under `'strict-dynamic'` nonce (`0` violations).
  2. Lazy `checkout.js` fetch triggered only on Pay interaction; zero secrets (`keySecret`, `webhookSecret`, session tokens) in HTML, URLs, `localStorage`, or `sessionStorage`.
  3. Guest (`d8c72698...`) & authenticated (`Shopper A`) prepaid orders created, initiated, HMAC-signed, gateway-verified (`CAPTURED`), confirmed (`CONFIRMED`), reloaded safely via SSR `/checkout/confirmation`, and responsive across `[320, 360, 390, 768, 1024, 1440]` (`8e5-prepaid-payment-ready.png`, `8e5-prepaid-confirmation-desktop.png`, `8e5-prepaid-confirmation-mobile.png`).
  4. Already-paid order rejects payment initiation (`409`); COD order (`879e85ef...`) confirms without loading Razorpay (`8e5-cod-confirmation.png`).
  5. Pending UPI (`authorized` -> `?paymentStatus=authorized` `"We're confirming your payment"`, `8e5-payment-pending.png`) transitions automatically to `CONFIRMED` after signed `payment.captured` webhook + background worker reconciliation.
  6. `60s` polling timeout retains unresolved `"Payment confirmation is still in progress"` state without claiming payment success/failure, then recovers via `"Check payment status now"` after delayed-capture webhook (`c23e8cb0...`).
  7. Network timeout on payment initiation enters `OUTCOME_UNKNOWN` and reuses exact same `Idempotency-Key`; modal dismissal -> `payment.failed` (`8e5-payment-retry.png`, `8e5-payment-recovery-mobile.png`) -> retry capture succeeds on **same single order** (`orders` count unchanged).
  8. Direct external `application/x-www-form-urlencoded` form POST `/api/v1/payments/callback/{attemptId}` with extra `returnUrl=https://evil.example/...` returns strict HTTP `303 See Other` to verified `kitroom.commerceos.local:3112/checkout/confirmation?...&paymentStatus=captured`; duplicate callback remains idempotent `303`.
  9. Cross-customer (`Shopper B`), cross-guest (anonymous visit without `cos_guest_order`), and cross-tenant (`Loomcraft -> Kitroom`) confirmation/initiation attempts rejected (`Order confirmation unavailable` / `404` / `403`); Loomcraft prepaid order confirmed with its own tenant `rzp_live_loomcraft_8e5` key (`8e5-loomcraft-confirmation.png`); expired order rejects payment (`409`) and shows terminal confirmation banner (`03383e58...`).
- **Automated Test Results (Executed Post-Final-Edit):**
  - `pnpm format:check` -> Passed (`All matched files use Prettier code style!`)
  - `pnpm -r peers check` -> Passed
  - `pnpm -r typecheck` (`6/6`) -> Passed
  - `pnpm lint` -> Passed (`0` errors, `0` warnings)
  - `pnpm -r test` -> **`203/203` passed across `44` files**:
    - `@commerceos/api-client`: `8/8` (`1` file)
    - `@commerceos/validation`: `7/7` (`1` file)
    - `@commerceos/ui`: `5/5` (`1` file)
    - `platform-admin`: `1/1` (`1` file)
    - `merchant-dashboard`: `2/2` (`1` file)
    - `@commerceos/storefront`: `180/180` across `39` files (including new `checkout-payment-and-confirmation.test.tsx` [`11/11`] & `checkout-confirmation-server.test.ts` [`5/5`], plus updated `auth-session.test.ts` [`8/8`], `bff-security.test.ts` [`12/12`], `csp-security.test.tsx` [`5/5`], `checkout-page-ui.test.tsx` [`4/4`], `checkout-order-placement.test.tsx` [`5/5`])
  - `pnpm -r build` (`6/6`) -> Passed (includes `ƒ /checkout`, `ƒ /checkout/confirmation`, `ƒ /api/[...path]`)
  - `pnpm openapi:check` -> Passed (`OpenApiContractSyncTest` `1/1` + `@hey-api/openapi-ts`)
  - `pnpm audit --audit-level=high` -> `0` high/critical vulnerabilities (`1` low + `1` moderate retained)
  - `git diff --check` -> Passed
- **Visual Evidence Inspected (`docs/evidence/phase-8e/8e5-*.png`):** `8e5-prepaid-payment-ready.png`, `8e5-payment-pending.png`, `8e5-payment-retry.png`, `8e5-prepaid-confirmation-desktop.png`, `8e5-prepaid-confirmation-mobile.png`, `8e5-cod-confirmation.png`, `8e5-payment-recovery-mobile.png`, `8e5-loomcraft-confirmation.png` (refined lifecycle badge copy to human-readable labels and switched pending prepaid card secondary link contrast from visual inspection of initial captures).
- **Database Preservation & External Verification Boundary:**
  - Persistent Compose PostgreSQL verified untouched after live acceptance: `Flyway V061` (`61` migrations), **`80` `FORCE RLS` tables**, `orders = 0`, `payment_transactions = 0`, `payment_attempts = 0`, `stock_reservations = 0`, `coupon_redemptions = 0`, `tenant_settings.cod_enabled = false`, and both pre-upgrade SQL backups preserved.
  - **`REAL_RAZORPAY_TEST_VERIFICATION_PENDING` Remains Open:** Real Razorpay sandbox API credentials are not configured in `.env`; live verification proves storefront integration, real backend adapter HTTP & HMAC logic, and worker webhook reconciliation via local simulated Razorpay API + intercepted `checkout.js`. Real provider sandbox execution remains an unresolved external gate.

---

## 15. Phase 8E.6 — Final Checkout, Transactional Integrity, Payment Security, End-to-End Regression & Closure

- **Closure Scope:** Zero backend production code changes, zero schema migrations (`NOT APPLICABLE — SCHEMA UNCHANGED`), zero new dependencies, and zero Phase 8F+ implementation. Only minimal safety/wrapping refinements and one regression test were added:
  - [`CheckoutPendingPaymentPoller.tsx`](file:///c:/Projects/CommerceOS/apps/storefront/src/components/checkout/CheckoutPendingPaymentPoller.tsx): Renamed post-timeout button copy from `"Retry payment method"` to `"Check or resume payment"` so unresolved/authorized UPI payments never imply blind duplicate charge creation (`data-slot="switch-to-retry-payment-btn"` retained).
  - [`CheckoutConfirmationView.tsx`](file:///c:/Projects/CommerceOS/apps/storefront/src/components/checkout/CheckoutConfirmationView.tsx) & [`CheckoutOrderResultCard.tsx`](file:///c:/Projects/CommerceOS/apps/storefront/src/components/checkout/CheckoutOrderResultCard.tsx): Added `break-words [overflow-wrap:anywhere]` on item titles and customization add-on rows (and `break-words` on metadata text) for clean `320px` wrapping.
  - [`checkout-payment-and-confirmation.test.tsx`](file:///c:/Projects/CommerceOS/apps/storefront/src/__tests__/checkout-payment-and-confirmation.test.tsx): Asserted `"Check or resume payment"` copy and added `"ignores forged paymentStatus=captured URL param when server order status is still PENDING_PAYMENT"`.

### 15.1 Integrated Golden Journey Matrix (`C01`–`C20`, Live `LIVE_8E6_ACCEPTANCE_OK`)

Executed against isolated disposable PostgreSQL clone (`cos-verify-8e6-pg`), separate API (`18086`) and worker (`local,worker --commerceos.payments.reconciliation.enabled=true --commerceos.payments.reconciliation.poll-delay-ms=500`) JVMs, Redis DB `7`, simulated Razorpay REST server (`18098`), and production-built Next.js storefront (`3113`):

| Journey | Result | Evidence |
|---|---|---|
| `C01` Anonymous browse without cart allocation | **PASS** | `carts` stayed `31 -> 31`; `/` CSP omits `razorpay.com`; `/checkout` CSP has nonce, exact Razorpay origins, zero `unsafe-eval`; `no-store, private, max-age=0` & `noindex, nofollow` verified |
| `C02` Catalog -> customized PDP -> drawer -> `/cart` -> `/checkout` | **PASS** | 2-line customized cart carried intact into checkout (`8e6-integrated-guest-checkout.png`) |
| `C03` Guest COD purchase (`UNREGISTERED`, tax-exempt) | **PASS** | `CONFIRMED\|139800\|0\|6000\|5000\|0\|150800\|DUE:150800`; `0` Razorpay SDK loads |
| `C04` Guest prepaid purchase | **PASS** | Captured via simulated Razorpay; confirmation reloaded cleanly |
| `C05` Authenticated COD purchase (`REGULAR` GST, `KA` intra-state) | **PASS** | `CONFIRMED\|69900\|6000\|5000\|71733\|4585\|4582\|0\|9167\|80900\|auth=true` (incl. shipping & COD fee GST @ `18%`) |
| `C06` Authenticated prepaid purchase (`REGULAR` GST, `DL` inter-state + `SAVE200`) | **PASS** | Saved-address radio rendered; switched to new `DL` address; `CONFIRMED\|149900\|20000\|6000\|121067\|0\|0\|14833\|14833\|135900\|auth=true` |
| `C07` Multi-line customization (`TEXT` + `NUMBER` + `OPTION_COMPONENT`) & `KIT10` | **PASS** | `ORD-2026-00002\|529600\|50000\|6000\|433299\|26152\|26149\|0\|52301\|485600\|items=2\|addons=3\|res=3\|red=1` |
| `C08` `409 QUOTE_CHANGED` with explicit ack & invalidation on edit | **PASS** | Preserved form values; submit disabled until delta ack; editing address line 1 invalidated ack |
| `C09` Stock conflict with preserved inputs | **PASS** | Depleted available stock respecting `chk_inventory_items_commitment_floor`; form inputs preserved |
| `C10` Duplicate order submission & idempotency replay | **PASS** | Double-click + Enter burst sent `1` POST; pre-clear replay returned `201` same `orderId`; 2nd-tab fresh key returned `409`; post-clear cookie returned `401` |
| `C11` Lost order response -> `OUTCOME_UNKNOWN` | **PASS** | Backend committed order before aborted response; UI entered `checkout-ambiguous-recovery`; zero PII/tokens in Web Storage |
| `C12` Order-submission reload & navigation recovery | **PASS** (with documented limitation) | Guest reload after unreceived `Set-Cookie: cos_guest_order` renders honest `"Your shopping bag session expired"` (`8e6-order-recovery-after-reload.png`); once headers are received or shopper is authenticated, `/checkout/confirmation?orderId=...` reloads cleanly |
| `C13` Payment initiation network failure | **PASS** | Aborted attempt entered `OUTCOME_UNKNOWN` and reused identical `cos-pay-*` `Idempotency-Key` on retry |
| `C14` Payment failure & same-order retry | **PASS** | Modal dismiss + `payment.failed` retried and captured on the same `orderId` (`0` duplicate orders) |
| `C15` Pending UPI & delayed confirmation | **PASS** | `AUTHORIZED` UPI timed out at real `60s` window, then settled to `CONFIRMED` after signed delayed `payment.captured` webhook |
| `C16` Pending-payment retry eligibility & forged URL check | **PASS** | Button reads `"Check or resume payment"` (`8e6-pending-payment-retry-protection.png`); forged `?paymentStatus=captured` stays `PENDING_PAYMENT`; backend returned `reusedExistingAttempt: true`, `payment_attempts` `1 -> 1` |
| `C17` Duplicate & invalid provider callbacks / webhooks | **PASS** | Invalid-sig & duplicate callbacks both returned canonical `303` without open redirect (`evil.example` stripped); duplicate webhooks returned `200` idempotently |
| `C18` Unauthorized confirmation, cross-tenant & BFF probes | **PASS** | Cross-customer `404`, unauth init `404`, missing CSRF `403`, untrusted `Origin` `403`, spoofed `X-Tenant-Id` `403`, forged `Host` `403`, invalid `Idempotency-Key` `422`, unexpected `grandTotalPaise` `400`, `DELETE` method `405`, `/api/v1/merchant/orders` `403`, webhook `403`, CRLF callback `400` |
| `C19` Mobile `320px` end-to-end customized order | **PASS** | Zero horizontal overflow across `[320, 360, 390, 768, 1024, 1440]`; `14`-char unbroken `print_name` (`ABCDEFGHIJ1234`, matching `maxGraphemesOverride: 14`) wraps cleanly (`8e6-mobile-customized-order.png`); `12/12` checkout inputs labeled |
| `C20` Loomcraft independent purchase journey | **PASS** | `cod_enabled=false` blocks COD; cross-tenant Kitroom init blocked `404`; prepaid uses isolated `rzp_live_loomcraft_8e6` key; `ORD-2026-00001` (`UNREGISTERED`, `tax=0`, `₹1,030.00`, `8e6-loomcraft-purchase-confirmation.png`) |

### 15.2 Financial Reconciliation Matrix (Disposable PostgreSQL Fixtures, Minor-Unit Paise)

| Journey | Scenario | Subtotal | Discount | Shipping | COD Fee | Taxable | CGST | SGST | IGST | Total GST | Grand Total | Check |
|---|---|---|---|---|---|---|---|---|---|---|---|---|
| `C03` | `UNREGISTERED` Guest COD (`2 × 69900`) | `139800` | `0` | `6000` | `5000` | — | `0` | `0` | `0` | `0` | `150800` | `cod_collections=DUE:150800` |
| `C07` | `REGULAR` KA 2-line + 3 add-ons + `KIT10` (cap `50000`) | `529600` | `50000` | `6000` | `0` | `433299` | `26152` | `26149` | `0` | `52301` | `485600` | `433299+52301=485600`; `items=2, addons=3, res=3, red=1` |
| `C05` | `REGULAR` KA Auth COD (`1 × 69900` + `18%` ship/COD GST) | `69900` | `0` | `6000` | `5000` | `71733` | `4585` | `4582` | `0` | `9167` | `80900` | `71733+9167=80900` |
| `C06` | `REGULAR` DL Auth Prepaid (`1 × 149900` − `SAVE200`) | `149900` | `20000` | `6000` | `0` | `121067` | `0` | `0` | `14833` | `14833` | `135900` | `121067+14833=135900` |
| `C20` | `UNREGISTERED` Loomcraft Prepaid (`1 × 95000`) | `95000` | `0` | `8000` | `0` | — | `0` | `0` | `0` | `0` | `103000` | `ORD-2026-00001` tenant-scoped |

### 15.3 Persisted Transactional Cardinality & Concurrency Observations

- **Historical `8E.5` Cardinality Explained (`orders=9, reservations=9, attempts=7, transactions=9, redemptions=0`):** Verified directly in `PaymentCaptureProcessor.java` (`processNonCaptureObservation` inserts `AUTHORIZATION` rows; `processCaptureObservation` inserts `CAPTURE` rows; `uk_payment_transactions_single_order_funding` allows at most one `CONFIRMED_ORDER`/`LATE_CAPTURE_RECOVERED` per order). In `8E.5`, 2 orders were COD (`1`) + expired prepaid (`1`) without payment attempts (`7` attempts), the 2 pending UPI orders produced `AUTHORIZATION` + later `CAPTURE` (`7 + 2 = 9` `payment_transactions`), and `8E.5` fixtures configured no coupons (`0` redemptions; `8E.4` tested coupon redemption separately).
- **Phase `8E.6` Disposable DB Counts (`dupFunding=0`):** `orders=11`, `order_items=12` (`C07` has 2 lines), `order_item_addons=5` (`C07` has 3, `C19` has 2), `stock_reservations=14` (`12` line items + `2` `OPTION_COMPONENT` sleeve patches), `stock_movements=40`, `coupon_redemptions=2` (`KIT10` + `SAVE200`), `cod_collections=3` (`C03`, `C05`, `C10`), `payment_attempts=7` (`C07`, `C15`, `C04`, `C06`, `C13`, `C19`, `C20`), `payment_transactions=8` (`AUTHORIZATION:IGNORED_NON_CAPTURE=1`, `CAPTURE:CONFIRMED_ORDER=7`), `order_status_history=18`, `audit_logs=137`, `outbox_events=31`.
- **Known Concurrency Maintenance Observation (Non-blocking, Unchanged Backend):** In `8E.5` under aggressive `poll-delay-ms=500`, the worker logged one PostgreSQL deadlock between `PaymentCaptureProcessor.persistCapturedFactInNewTx` (`payment_attempts -> payment_transactions`) and Phase 2 / lease finalization (`payment_transactions -> payment_attempts`); PostgreSQL aborted one victim transaction and `WorkerPaymentReconciliationScheduler` cleanly retried with zero lost capture facts or duplicate funding. In `8E.6`, `workerDeadlocks: []`. Recorded honestly as a backend lock-ordering cleanup candidate outside storefront Phase 8E scope.
- **Browser Reload & Pending Confirmation Limitations (Documented Honestly):**
  - `logicalAttemptRef` / `pendingAmbiguousAttempt` live strictly in React component memory (`CheckoutForm.tsx`) so zero PII/tokens/attempt secrets are persisted in Web Storage. If a guest's HTTP response is lost before receiving `Set-Cookie: cos_guest_order`, reloading `/checkout` cannot recover the unreceived cookie and honestly shows `"Your shopping bag session expired"`.
  - `CheckoutConfirmationView.tsx` gates the auto-poller on `paymentStatusParam === "authorized"` because `OrderPlacementResponse` does not expose `latestAttemptState`; server-side `PaymentInitiationService.handleExistingAttempt` and `PaymentOutcomeUncertainty.blocksBlindRetry()` enforce the actual retry safety invariant (`reusedExistingAttempt: true`, `1 -> 1`).

### 15.4 Final Backend, Workspace, Database & Provider Verification

- **Backend (`.\apps\backend\mvnw.cmd -f apps\backend\pom.xml -B -ntp clean verify`):** `BUILD SUCCESS` — **`686/686` tests across `127` Surefire suites** (`0` failures, `0` errors, `0` skipped), Checkstyle **`0`** violations, Spotless (`878` Java + `7` format files) clean, CycloneDX BOM **`184`** components, repackaged JAR `102,388,541` bytes.
- **Workspace Gates:** `pnpm openapi:check` (`OpenApiContractSyncTest` `1/1`, `openapi-ts` clean), `pnpm format:check` clean, `pnpm -r peers check` exit `0`, `pnpm typecheck` `6/6`, `pnpm lint` exit `0`, `pnpm test` **`204/204` across `44` files** (`packages/api-client` `1/8`, `packages/validation` `1/7`, `packages/ui` `1/5`, `apps/platform-admin` `1/1`, `apps/merchant-dashboard` `1/2`, `apps/storefront` **`39/181`**), `pnpm build` **`6/6`**, `pnpm audit --audit-level=high` exit `0` (`1 low | 1 moderate` transitive advisories retained), `git diff --check` clean.
- **Persistent Database Preservation (`NOT APPLICABLE — SCHEMA UNCHANGED`):** Read-only check on `commerceos-postgres` confirmed `Flyway V061` (`61/61` migrations, `0` failed; checksums `V059=1111912346`, `V060=-1656724864`, `V061=1613381426`), `80` `FORCE RLS` tables, `app_runtime` (`rolsuper=f`, `rolbypassrls=f`, `rolcanlogin=t`), `orders=0`, `payment_transactions=0`, `payment_attempts=0`, `stock_reservations=0`, `coupon_redemptions=0`, `carts=31`, both tenants `cod_enabled=f` / `UNREGISTERED`, and both external backups preserved (`commerceos-pre-7d6-v055-20261216.sql` `1,001,642` bytes; `commerceos-pre-7e6-v059-20261217.sql` `537,525` bytes).
- **Real Provider Verification Boundary:**

| Verification Category | Status |
|---|---|
| Storefront SDK integration | **Verified** (lazy nonce-aware loader + intercepted `checkout.js`) |
| Backend payment orchestration | **Verified** (`686/686` backend + real adapter HTTP/HMAC) |
| Simulated provider lifecycle | **Verified** (`LIVE_8E5_ACCEPTANCE_OK`, `LIVE_8E6_ACCEPTANCE_OK`) |
| Real Razorpay sandbox | **Pending** (`REAL_RAZORPAY_TEST_VERIFICATION_PENDING`) |
| Production payment readiness | Subject to `R-02`–`R-05`, `R-07`, CA/GST & DPDP reviews, `MAIN_PROTECTED=False` |

### 15.5 Phase 8F Handoff (Shopper Auth, Account, Cart Merge & Tracking — NOT Started)

- **Existing Shopper & Guest Primitives:** `cos_shopper` `Path=/` SSR session cookie + `X-CSRF-Token` double-submit; opaque guest cart cookie (`cos_guest_cart`/`__Host-cos_guest_cart`) and multi-order guest cookie (`cos_guest_order`/`__Host-cos_guest_order`).
- **Checkout & Ownership Integration:** Authenticated `/checkout` already consumes `GET /api/v1/account/profile` and `GET`/`POST /api/v1/account/addresses`; order status enforces owning shopper or guest order cookie scoped by trusted tenant host (`GET /api/v1/checkout/orders/{orderId}/status`).
- **Still Blocked in `proxy-policy.ts` (Default-Deny for Phase 8F):** `POST /api/v1/cart/merge`, `/api/v1/account/orders/**`, `/api/v1/account/returns/**`, `/api/v1/account/privacy-requests/**`, and shopper auth registration/password/verification flows (`/api/v1/auth/{register,verify-email,forgot-password,reset-password}`) remain blocked until Phase 8F explicitly allowlists and secures them. Guest confirmation currently runs exclusively at `/checkout/confirmation`; `/track` OTP exchange remains Phase 8F.
