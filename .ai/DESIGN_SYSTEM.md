# CommerceOS — Design System and UX Specification

Status: Phase 0 remediated v0.2 | Reference tenant: Kitroom | Target: **WCAG 2.2 AA** | Aesthetic: Quiet, premium, editorial storefront and practical dense merchant workspace (no gratuitous gradients, glassmorphism, emoji icons, or decorative pill clutter).

## 1. Principles
- **Photography and hierarchy first:** Product imagery, crisp typography, and deliberate whitespace create structure. Neutral surfaces (`#FAFAF8` / `#FFFFFF`), restrained hairline borders (`#E4E4E7`), one intentional brand accent (`accent`).
- **Accessible by constraint:** Merchants configure brand logo, solid accent color, and typography preset only (`ADR-016`). Platform computes or rejects unsafe contrast before publish and protects `accent-ink`, `focus`, and dashboard identity.
- **Mobile-first storefront; desktop-first practical workspace:** Storefront optimized from `360px` upward (`320px` reflow verified); Merchant & Platform dashboards optimized for high-signal tables/forms while supporting urgent mobile order actions.
- **No dark patterns or fake states:** Zero fake scarcity timers, zero hidden COD/shipping fees, zero mock-only buttons.

## 2. Semantic Tokens & Verified WCAG 2.2 AA Contrast Matrix
All tokens live in `packages/ui` CSS variables (`@theme` for Tailwind CSS v4). Never hardcode raw hex values in feature components.

| Token | Value | Purpose |
|---|---|---|
| `--cos-canvas` | `#FAFAF8` | Primary storefront/workspace page canvas |
| `--cos-surface` | `#FFFFFF` | Card, modal, input, and drawer surfaces |
| `--cos-surface-subtle` | `#F4F4F5` | Subtle table headers, secondary chips, recessed wells |
| `--cos-ink` | `#171717` | Primary headings and body text |
| `--cos-ink-muted` | `#52525B` | Secondary text, labels, badge text on tinted surfaces |
| `--cos-ink-subtle` | `#71717A` | Metadata/captions **strictly on `#FFFFFF` or `#FAFAF8` only** |
| `--cos-border` | `#E4E4E7` | Non-interactive card/divider hairlines |
| `--cos-border-strong` | `#85858E` | Interactive input/checkbox/radio/switch boundaries (`ADR-016`) |
| `--cos-accent` / `--cos-on-accent` | `#171717` / `#FFFFFF` | Solid primary button fill & derived text (`>= 4.5:1` enforced) |
| `--cos-accent-ink` | `#171717` | Protected high-contrast link/active-tab text (`>= 4.5:1` on canvas/surface; never overwritten by light merchant accents) |
| `--cos-focus` | `#2563EB` | `2px` solid focus outline (`2px` offset); adapts only if background contrast < 3:1 |
| `--cos-success` / `--cos-success-bg` | `#166534` / `#F0FDF4` | Confirmed, captured, in-stock, verified (`6.81:1`) |
| `--cos-warning` / `--cos-warning-bg` | `#92400E` / `#FFFBEB` | Pending payment, low stock, past-due grace (`6.84:1`) |
| `--cos-danger` / `--cos-danger-bg` | `#B91C1C` / `#FEF2F2` | Validation errors, out-of-stock, refund/suspend (`5.91:1`) |
| `--cos-info` / `--cos-info-bg` | `#1D4ED8` / `#EFF6FF` | Processing, shipped, support-access notice (`6.16:1`) |

### Mathematically Verified WCAG 2.2 AA Contrast Matrix (`2026-11-29`)
| Foreground Token | `surface` `#FFFFFF` | `canvas` `#FAFAF8` | `surface-subtle` `#F4F4F5` | `success-bg` `#F0FDF4` | `warning-bg` `#FFFBEB` | `danger-bg` `#FEF2F2` | `info-bg` `#EFF6FF` | WCAG Rule |
|---|---|---|---|---|---|---|---|---|
| `border-strong` (`#85858E`) | **3.66:1** | **3.50:1** | **3.33:1** | **3.49:1** | **3.53:1** | **3.34:1** | **3.36:1** | SC 1.4.11 (`>=3.0:1` PASS ALL) |
| `ink` (`#171717`) | **17.93:1** | **17.15:1** | **16.31:1** | **17.13:1** | **17.29:1** | **16.39:1** | **16.47:1** | SC 1.4.3 (`>=4.5:1` PASS ALL) |
| `ink-muted` (`#52525B`) | **7.73:1** | **7.40:1** | **7.03:1** | **7.38:1** | **7.45:1** | **7.07:1** | **7.10:1** | SC 1.4.3 (`>=4.5:1` PASS ALL) |
| `ink-subtle` (`#71717A`) | **4.83:1** | **4.62:1** | *4.40:1* (disallowed) | **4.62:1** | **4.66:1** | *4.42:1* (disallowed) | *4.44:1* (disallowed) | Use `ink-muted` on tinted/subtle surfaces |
| `focus` (`#2563EB`) | **5.17:1** | **4.95:1** | **4.70:1** | **4.94:1** | **4.98:1** | **4.72:1** | **4.75:1** | SC 2.4.11/1.4.11 (`>=3.0:1` PASS ALL) |

## 3. Typography, Spacing & Responsive Breakpoints
- **Fonts (self-hosted):** `Geist` / `Manrope` (storefront presets), `Geist` / `Inter` (dashboards). Body `16px` storefront (`14px` dashboard), line-height `1.4–1.6`; metadata `12–13px` minimum; hero `28–40px` mobile / `40–64px` desktop, `h1` `28–36px`, `h2` `20–24px`, `h3` `16–18px` (`1.1–1.25` line-height). `font-variant-numeric: tabular-nums` on all INR prices, SKUs, and tables.
- **Spacing & Radius:** Scale `4, 8, 12, 16, 20, 24, 32, 40, 48, 64, 80, 96px`. Radii: `4px` inputs, `6px` buttons, `8px` cards, `12px` modals, `full` pills/avatars only. Shadows reserved for popovers/modals/drawers.
- **Breakpoints & Layout:** Minimum tested `360px` (reflow `320px`), `640 sm`, `768 md`, `1024 lg`, `1280 xl`, `1536 2xl`. Max content `1440px` (`16px` mobile / `24px` tablet / `40px` desktop padding). Product grids: `2` cols mobile, `3` tablet, `4` desktop; `4:5` image ratio with explicit `width`/`height` (zero CLS) and `loading="lazy"` below fold.
- **Motion:** `120–250ms ease-out`; wrap animations in `prefers-reduced-motion: reduce`; zero scale transforms that cause layout shift; `cursor-pointer` on interactive cards/buttons; SVG icons via `lucide-react` (`24x24` viewBox, zero emoji icons).

## 4. Component & Interactive State Standards
- **Buttons & Submit Safety:** `>= 44x44px` touch target on mobile; distinct loading spinner + `disabled` + `aria-busy="true"` during mutation; stable `Idempotency-Key` prevents duplicate orders/payments.
- **Inputs & Accessible Auth (WCAG 2.2 SC 3.3.8):** Persistent visible `<label for>`, `aria-describedby` hints & inline field errors below the field, `role="alert"` summary for submit failures, `autocomplete` attributes (`email`, `tel`, `postal-code`, `current-password`, `new-password`, `one-time-code`). **Never disable paste** on password, TOTP, or OTP inputs.
- **Focus & Modals (WCAG 2.2 SC 2.4.11):** Focus traps in modals/drawers restore focus on close; `scroll-padding-bottom` ensures sticky bars never obscure focused inputs; hide/unstick mobile PDP bottom bars whenever an input/keyboard or checkout form is active.
- **Loading, Empty, Error & Offline States:**
  - *Skeletons:* Match exact card/table dimensions (`4:5` aspect boxes) to prevent CLS.
  - *Empty states:* Actionable message + primary recovery button (`"Clear filters"`, `"Browse all collections"`, `"Add first product"`).
  - *Error recovery:* Preserve all form inputs on recoverable API `409`/`422`/`503` errors; distinguish retryable network failures from terminal validation errors.
- **Checkout, Quote-Changed & Payment-Pending States:**
  - *Quote changed (`409 QUOTE_CHANGED`):* Render an inline comparison card (`Old Total` vs `Updated Total`, highlighting item/shipping/coupon delta) with explicit **"Accept updated total & continue"** confirmation (`BR-MONEY-03`).
  - *Payment pending (`PENDING` / UPI collect):* Display explicit countdown/status check state (*"Awaiting payment confirmation. If debited, do not pay again — checking status automatically."*), automatic backoff polling (`GET /checkout/orders/{id}/status`), and manual **"Refresh payment status"** action.
  - *Mobile checkout:* Collapsible order summary accordion at top, native numeric keypad (`inputMode="numeric"`) for PIN/phone/print-number, sticky footer omitted inside active input forms so virtual keyboards never trap buttons.
- **Jersey / Product Customization Preview:** Structured inline add-on controls with live summary card (`Kit: Home 26/27 · Size: M · Print: ARJUN #10 · +UCL Patch · +₹450`) and explicit non-returnable custom-print notice (`BR-RET-01`) before Add to Cart.

## 5. Application Navigation & Routes
- **Storefront:** `/`, `/collections/[slug]`, `/products`, `/products/[slug]`, `/cart`, `/checkout`, `/checkout/confirmation`, `/track`, `/account/*`, `/pages/[slug]`.
- **Merchant Dashboard (`232–248px` sidebar, `64px` collapsed, mobile sheet nav):**
  - *Commerce:* `/overview`, `/orders`, `/orders/:id`, `/returns`, `/customers`, `/discounts`
  - *Catalog & Inventory:* `/products`, `/products/new`, `/products/:id`, `/collections`, `/size-guides`, `/inventory`
  - *Storefront:* `/storefront/theme`, `/storefront/pages`
  - *Settings & Admin:* `/analytics`, `/payments`, `/shipping`, `/staff`, `/billing`, `/onboarding`, `/settings`, `/audit`
  - Top bar includes **Tenant Workspace Switcher** (authorized memberships only; updating `X-Tenant-Id` and purging cross-tenant TanStack Query caches on switch).
- **Platform Admin (visually distinct shell + high-contrast active `Support Grant` banner when scoped):** `/tenants`, `/tenants/:id`, `/plans`, `/subscriptions`, `/domains`, `/operations`, `/support`, `/audit`, `/analytics`.

## 6. Reviewable Low-Fidelity Wireframes (Phase 0C Baseline)

### Wireframe A — Mobile & Desktop Storefront PDP (Jersey Customization + Size Guide)
```text
Mobile (360px)                               Desktop (1280px)
+----------------------------------+         +----------------------------------------------------+
| [=] KITROOM           [Search][C]|         | KITROOM      Shop  Collections  Track    [Account] |
+----------------------------------+         +----------------------------------------------------+
| [ 4:5 Product Gallery Carousel ] |         | +--------------------+  Home > Kits > Apex FC 26/27|
|   < o * o o >                    |         | |                    |  Apex FC Home Jersey 26/27  |
+----------------------------------+         | |   4:5 Main Image   |  INR 2,499 (incl. taxes)    |
| Apex FC Home Jersey 26/27        |         | |                    |  [In stock - Ships 24h]     |
| INR 2,499  (Origin: India)       |         | +--------------------+  Size: [S][M*][L][XL] [Guide]|
| Size*: [S] [M*] [L] [XL]         |         | [Thumb][Thumb][Thumb]  ----------------------------|
| [View Size Guide (cm/in)]        |         |                         Optional Add-Ons:           |
|----------------------------------|         |                         [x] Name & Number (+INR 350)|
| Optional Personalization:        |         |                           Name [ARJUN  ] Num [10 ] |
| [x] Custom Name/Number (+350)    |         |                         [ ] League Sleeve Patch (+250|
|   Name: [ARJUN       ] (5/20)    |         |                         Summary: M + ARJUN #10     |
|   Number: [10 ] (00-99)          |         |                         Total: INR 2,849           |
| [ ] League Patch (+250) [In Stock|         |                         [   Add to Cart (INR 2,849) ]|
| Note: Custom prints non-returnabl|         |                         Note: Custom prints non-ret. |
|----------------------------------|         |                         [Check PIN Delivery: 560001] |
| [ Add to Cart - INR 2,849      ] |         +----------------------------------------------------+
+----------------------------------+
```

### Wireframe B — Checkout & Payment Pending / Quote-Changed Recovery
```text
+-------------------------------------------------------------------+
| KITROOM Checkout                                   [Back to Cart] |
+------------------------------------+------------------------------+
| 1. Contact & Shipping Address      | Order Summary (Collapsible)  |
|  Email: [alex@example.com        ] |  Apex FC Home (M) x1   2,499 |
|  Name:  [Alex Sharma             ] |  + Print ARJUN #10       350 |
|  Phone: [9876543210  ] (10 digits) |  ----------------------------|
|  PIN:   [560001] -> Deliverable    |  Subtotal:             2,849 |
|  Address / City / State            |  Coupon [KIT10] Apply:  -285 |
|                                    |  Shipping (Standard):     79 |
| 2. Payment Method                  |  Tax (CGST+SGST incl.):  137 |
|  (o) Prepaid (UPI / Card / NetBank)|  ============================|
|  ( ) Cash on Delivery (+INR 49 fee)|  Grand Total:      INR 2,643 |
|                                    |                              |
| [!] Quote Changed Banner (on 409): | [x] Agree to Terms & Policies|
|  Total updated 2,594 -> 2,643 (+49)| [   Pay INR 2,643 Now      ] |
+------------------------------------+------------------------------+

Confirmation (/checkout/confirmation - Pending UPI State):
+-------------------------------------------------------------------+
| [!] Awaiting Payment Confirmation  | Order #KIT-2026-00142        |
| Approve the UPI request in your    | Checking automatically (12s) |
| app. Do NOT pay again if debited.  | [Refresh Payment Status]     |
+-------------------------------------------------------------------+
```

### Wireframe C — Merchant Workspace (Order Detail, Fulfilment & Refund Modal)
```text
+---------------+---------------------------------------------------+
| Store: Kitroom| Orders / #KIT-2026-00142       [Print] [Refund]   |
| [Switch v]    +---------------------------------------------------+
|---------------| Status: PROCESSING | Payment: CAPTURED | COD: N/A |
| Commerce      |---------------------------------------------------|
|  Overview     | Items Snapshot              | Customer & Shipping |
| >Orders       |  Apex Home (M)              |  Alex Sharma        |
|  Returns      |   + ARJUN #10 | +UCL Patch  |  560001 Bengaluru KA|
|  Customers    |   Ord:1 Alloc:1 Ship:0 Ret:0|  Phone: +91-98765.. |
|  Discounts    |-----------------------------+---------------------|
| Catalog       | Fulfilment (Shipment #1)    | Payment & Timeline  |
|  Products     |  [Pack Items] [Dispatch/AWB]|  10:02 Order Placed |
|  Size Guides  |  Carrier: Shiprocket/Manual |  10:03 Razorpay Cap |
|  Inventory    |  Invoice: Generated on Ship |  10:15 Packed       |
| Store/Admin   +---------------------------------------------------+
|  Theme/Pages  | Refund Modal (Step-up MFA if >= INR 5,000):       |
|  Staff/Audit  |  Paid: 2,643 | Refunded: 0 | Available: 2,643     |
|  Billing      |  [x] Item #1 (2,279) [ ] Shipping (79)            |
+---------------+  Reason: [Defective print] [Confirm Refund]       +
```
