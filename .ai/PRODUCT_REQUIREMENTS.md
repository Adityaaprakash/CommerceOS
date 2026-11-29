# CommerceOS — Product Requirements

Status: Phase 0 remediated baseline v0.2 | Date: 2026-11-29 | Owner: product/engineering

## 1. Vision and positioning
CommerceOS is a hosted, white-label, multi-tenant B2B commerce SaaS platform for independent physical-goods retailers. **Kitroom**, a fictional football jersey storefront, is the reference tenant configuration—not a bespoke fork, and the underlying platform schema/domain models remain strictly domain-neutral. India-first, INR, one store and one stock location per tenant in v1. Every merchant is the **seller of record**; CommerceOS sells software subscriptions and optional onboarding services. CommerceOS is **not** a marketplace, Merchant of Record, or pooled payment aggregator. Product and demo names are provisional pending trademark/domain checks (`R-01`).

## 2. Problems and goals
- Replace fragmented social-media/WhatsApp selling with a branded catalog, dependable checkout, and structured operational dashboard.
- Allow a nontechnical merchant to configure products, attributes, add-ons, size guides, orders, returns, and metrics without developer intervention.
- Reuse one multi-tenant platform across independent merchants with strict data, identity, cache, and storefront isolation.
- Deliver a mobile-first, accessible (WCAG 2.2 AA), SEO-clean, quiet editorial storefront and practical dense merchant workspace.
- Make payment, stock, fulfilment, and subscription billing failures recoverable without data corruption or silent overcharging.

## 3. Users and jobs
| Persona | Primary job | Success condition |
|---|---|---|
| Guest shopper | Find, configure, and purchase products | Checks out without forced account creation; tracks orders safely via verified email/OTP or scoped order session |
| Registered shopper | Track and manage purchases on a specific store | Account isolated per merchant storefront; accesses only own orders and eligible cancellations/returns/privacy requests |
| Owner | Launch and operate a branded store | Completes onboarding, payment/shipping connection, test checkout, and publish checks without developer help |
| Store manager | Maintain catalog and fulfil orders | Works strictly within assigned permissions plus optional explicit extra grants |
| Fulfilment staff | Pick, pack, ship, and record exceptions | Cannot alter prices, issue refunds, or view SaaS billing |
| Finance staff | Reconcile payments, COD, refunds, and exports | Every monetary change is permissioned, audited, and traceable |
| Platform operator | Provision, support, monitor, and bill tenants | Separate identity pool, mandatory MFA, approved time-limited support grants (`<=60 min`), full audit |

## 4. Core journeys and acceptance
1. **Merchant onboarding:** Signup -> email verification -> create store -> configure legal/GST details, policies, catalog, size guides, tax rules, shipping zones, and payment credentials (`TEST` mode initially) -> preview -> run isolated test checkout -> switch to verified `LIVE` payment credentials -> pass publish checklist -> publish storefront. Publish checks fail with actionable errors.
2. **Shopper purchase:** Browse -> filter/search -> select purchasable variant -> optionally configure customization add-ons -> cart -> verified server quote (including tax/shipping/coupon/COD rules) -> address & PIN serviceability -> hosted prepaid checkout or eligible COD -> confirmation -> private verified tracking.
3. **Merchant fulfilment:** View confirmed order -> pick/pack -> create shipment (courier adapter or manual carrier) -> capture tracking & issue sequential GST/commercial invoice (on dispatch per ADR-009, subject to tax validation) -> handle delivery or RTO exceptions. No shipment for unconfirmed prepaid orders.
4. **Cancellations, returns & refunds:** Customer requests pre-pack cancellation (auto-approved if `CONFIRMED` and zero units packed/shipped) or post-pack review (`PROCESSING`); post-delivery return request -> merchant review -> pickup/receive -> inspect -> restock sellable goods (or quarantine damaged/customized goods) -> idempotent refund/credit note or linked replacement order (`equal-price exchange`).
5. **SaaS lifecycle:** Trial or assisted onboarding -> paid subscription -> renewal/failure -> grace period (`7d` default) -> safe restricted mode (new sales/publishing blocked; existing order fulfilment, refunds, tracking, export, and billing recovery preserved) -> recovery or retention-aware offboarding (`slug` permanently reserved against impersonation).

## 5. Scope and release strategy
- **P0 (Commercial v1 gate):** Multi-tenant isolation (`ADR-002`/`003`), fixed-role RBAC + explicit grants, domain-neutral catalog with attributes/variants/add-ons/size guides, atomic inventory + component add-ons, search/autocomplete, cart/merge, server checkout quotes, merchant-owned Razorpay checkout + webhooks + reconciliation + COD ledger, shipping zones/Shiprocket/manual fallback, orders/cancellations/returns/equal-price exchanges/refunds/GST invoices & credit notes, tenant-scoped customer accounts, reliable transactional email, analytics, formula-safe CSV exports, constrained theme draft/preview/publish/rollback, custom domain DNS/TLS, entitlements/billing, platform admin + support grants, ClamAV/S3 media security, backups, and security controls.
- **Assisted Pilot Gate (Pre-v1 milestone, see [DEVELOPMENT_ROADMAP.md](./DEVELOPMENT_ROADMAP.md)):** Narrower production subset with manually invoiced plans/assisted onboarding, **zero** compromise on RLS, payment verification, stock atomicity, legal disclosures, or backup/restore gates.
- **P1 (Post-launch):** Wishlist, verified reviews, bulk CSV import, consent-based abandoned-cart recovery, automated rule-based collections, advanced reports, custom merchant DKIM email domains, custom RBAC roles, WhatsApp notifications.
- **P2 (Later expansion):** Multi-store/multi-warehouse, marketplace settlement, loyalty/gift cards, multi-currency, multilingual, POS, AI merchandising.
- **Explicit exclusions:** Pooled funds / marketplace payouts (Razorpay Route), card PAN/CVV vaulting, arbitrary merchant JS/HTML/CSS, unrestricted drag-and-drop builder, microservices/Kubernetes/Kafka, cross-border sales, regulated goods, automated legal/tax advice. No counterfeit goods or unlicensed real-club/brand trademarks; Kitroom fixtures/demos use **strictly fictional clubs and original/licensed artwork**.

## 6. Product experience
- **Storefront (Next.js):** Editorial landing, collections/catalog, search, domain-neutral PDP (supporting Kitroom jersey print/patch add-ons & size guide modal), cart, checkout, confirmation, tenant-scoped account, verified guest order tracking, legal/policy/grievance pages, error/empty states.
- **Merchant Workspace (Vite):** Overview, catalog, size guides, collections, inventory, orders, cancellations/returns, customers, coupons, analytics, storefront theme/pages, shipping/payments, staff, billing/settings, onboarding, audit.
- **Platform Admin (Vite):** Tenants, plans, subscriptions, custom domains, operations/outbox/webhooks, just-in-time support grants, platform audit, aggregate metrics (zero customer PII).
- See [DESIGN_SYSTEM.md](./DESIGN_SYSTEM.md) for tokens, WCAG 2.2 AA targets, and wireframes.

## 7. Metrics and measurable targets (Planning Objectives — Not Measured SLAs)
| Metric | Definition / initial planning target |
|---|---|
| Merchant activation | Published store + completed test checkout + verified live gateway; measure time to activation |
| Pilot validation | >= 1 real merchant completes onboarding, live sale, fulfilment, and refund/exception rehearsal |
| Checkout conversion | Completed orders / unique checkout sessions (separate prepaid capture vs COD confirmation) |
| Net product sales | Recognized item revenue after discounts and item refunds, excluding shipping/tax; separate GMV vs SaaS MRR |
| Reliability | Target 99.9% monthly availability for critical storefront/checkout paths, measured externally |
| Latency | p95 <= 300 ms for first-party APIs under baseline load, excluding external provider wait |
| Web vitals | LCP <= 2.5s, INP <= 200ms, CLS <= 0.1 at p75 on representative routes/devices |
| Recovery | Target RPO <= 1h, RTO <= 4h, verified via isolated restore drill |
| Isolation | Zero cross-tenant leaks; mandatory adversarial test suite pass |
| Accessibility | WCAG 2.2 AA target verified via automated axe + manual keyboard/screen-reader checks |

## 8. Commercial model & provisional entitlement matrix
Provisional pricing hypotheses (plus applicable GST; optional assisted setup fee ₹3,000–8,000; merchant pays gateway/courier/domain fees directly):
- **Starter:** ₹799 / month
- **Growth:** ₹1,499 / month
- **Pro:** ₹2,999 / month

Provisional configurable entitlement matrix (enforced server-side via versioned `plans` + `entitlements` + atomic `usage_counters`; core security, existing order fulfilment, refunds, tracking, and exports are **never** paywalled):

| Entitlement key | Starter (₹799) | Growth (₹1,499) | Pro (₹2,999) | Notes |
|---|---|---|---|---|
| `max_products` | 100 | 500 | 2,500 | Active + draft products |
| `max_skus` | 500 | 2,500 | 15,000 | Active variants |
| `max_monthly_orders` | 250 | 1,500 | 10,000 | Soft alert at 80%; configurable grace/upgrade prompt |
| `max_staff_seats` | 2 | 5 | 15 | Excludes primary owner or counts total active memberships (configurable) |
| `max_storage_mb` | 1,024 (1 GB) | 5,120 (5 GB) | 25,600 (25 GB) | Product media + assets |
| `custom_domain_enabled` | `false` (subdomain only) | `true` (1 primary) | `true` (1 primary) | Subdomain always included |
| `analytics_retention_days` | 90 | 365 | 730 | Aggregate reporting window |
| `feature_addons_enabled` | `true` (up to 5 definitions) | `true` (up to 25) | `true` (unlimited/100) | Customization add-ons |
| `feature_coupons_enabled` | `true` (up to 10 active) | `true` (up to 50) | `true` (unlimited/200) | Promo codes |
| `feature_csv_exports` | `true` (rate-limited) | `true` | `true` | Compliance/accounting export never blocked permanently |
| `remove_platform_badge` | `false` | `true` | `true` | Storefront footer badge |

All pricing and limits remain **Provisional** pending 10–15 merchant interviews (`R-02`) and unit economics validation before commercial lock.

## 9. Constraints and commercial launch blockers
- **Payment provider (`R-03`):** Validate Razorpay merchant-credential onboarding vs Razorpay Partner OAuth approval, webhook behavior, and SaaS subscription e-mandate limits (RBI pre-debit notification & ₹15,000 AFA ceiling).
- **Courier contract (`R-04`):** Validate Shiprocket (or alternative courier) API rate limits, COD remittance webhooks/APIs, reverse pickup coverage, and SLA.
- **India legal & tax (`R-05`):** Obtain professional legal/CA review on GST registration handling (`REGULAR` / `COMPOSITION` / `UNREGISTERED`), CGST+SGST vs IGST place of supply, apparel GST slab thresholds, dispatch-based invoicing vs advance-receipt rules, Credit Notes, Consumer Protection (E-Commerce) Rules (`country_of_origin`, seller/grievance officer disclosure), and India DPDP Act/Rules (DPBI active Nov 2025, Consent Manager Nov 2026, full enforcement May 2027).
- **IP & Brand (`R-01`, `R-10`):** Complete trademark/domain checks and keep all Kitroom demos strictly fictional and trademark-safe.
- **Synthetic dev data:** Never use real customer PII in development, tests, or prompts.

## 10. Release sign-off
Owner approves scope, ADRs, and gate decisions; engineering verifies automated tests, threat model, restore drills, provider reconciliation, and observability; pilot merchant verifies live order and exception workflows. Unresolved P0 gaps block **Full Commercial v1** unless explicitly reclassified via documented ADR. [CURRENT_STATE.md](./CURRENT_STATE.md) records verified evidence only.
