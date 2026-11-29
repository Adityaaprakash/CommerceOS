# CommerceOS — Feature Specification

Status: Phase 0 remediated v0.2. P0 = Commercial v1 gate (`P0-Pilot` noted where core to Assisted Pilot); P1/P2 = post-launch. IDs are stable traceability keys. [BUSINESS_RULES.md](./BUSINESS_RULES.md) takes precedence for all domain invariants.

## 1. Storefront and customer accounts
| ID | Priority | Capability and acceptance |
|---|---|---|
| SF-01 | P0 (Pilot) | Resolve verified normalized host to published tenant (`storefront_published = true` and `status IN (ACTIVE, RESTRICTED)` for order continuity, blocking checkout if `RESTRICTED`); unknown/unpublished/suspended stores fail closed with neutral unavailable state. |
| SF-02 | P0 (Pilot) | Home sections: announcement, hero, featured collections, new arrivals, trust/policy strip, footer; responsive and schema-constrained. |
| SF-03 | P0 (Pilot) | Catalog cards, full-text + prefix/trigram search suggestions, attribute/category/price/availability filters, sort, URL-persisted state, cursor/page navigation, no-results recovery. |
| SF-04 | P0 (Pilot) | Domain-neutral PDP: gallery, descriptive alt text, price/compare-at price, reusable/override **size guide** (`cm`/`in` toggle, fit notes), variant selection, stock availability, country of origin, shipping/return disclosures; invalid combinations disabled. |
| SF-05 | P0 (Pilot) | Configurable attributes & priced add-ons (supporting Kitroom jersey attributes—club/country/league/season/edition/kit/sleeve—and optional name/number/patch add-ons with live summary preview and server-side validation). |
| SF-06 | P0 (Pilot) | Cart drawer/page, add/update quantity/remove, subtotal/warnings; guest session survives refresh; deterministic merge on storefront login (`BR-CART-02`). |
| SF-07 | P0 (Pilot) | Guest-first & account checkout: recipient name, 10-digit Indian phone, address, PIN serviceability check, shipping method/rate quote, coupon code, itemized tax/fee/total quote, explicit policy disclosures. |
| SF-08 | P0 (Pilot) | Hosted Razorpay prepaid checkout (`TEST` pre-publish vs `LIVE`) with verified server/webhook confirmation, `303 GET` redirect callback safety, pending/retry flow, and eligible COD; double-submit idempotent. |
| SF-09 | P0 (Pilot) | Order confirmation & private tracking (`/track`): verified `orderNumber + email` OTP or one-time email token exchanged into `HttpOnly` cookie (never reusable URL session tokens); invoice download where issued. |
| SF-10 | P0 (Pilot) | Tenant-scoped shopper auth (`/auth/*`): signup, email verification, login/logout, password reset, profile, saved addresses, own order history, pre-pack auto-cancel / post-pack cancel request, return request, and DPDP export/deletion request (also accessible via verified guest email for guest buyers). |
| SF-11 | P0 (Pilot) | Storefront policy & legal disclosure pages (`/pages/[slug]`): Contact, Shipping, Privacy, Terms, Returns, Seller Legal Details, Grievance Officer contact (`ME-13`). |
| SF-12 | P0 (Pilot) | Canonical URLs per primary verified host, product/JSON-LD metadata, per-tenant dynamic `sitemap.xml`, `robots.txt`; private/preview/checkout/account routes marked `noindex, no-store`. |
| SF-13 | P1 | Wishlist, verified-purchase product reviews with moderation, recently viewed items. |
| SF-14 | P2 | Personalized recommendations, product comparison, localization/multi-currency, loyalty, gift cards. |

## 2. Merchant workspace
| ID | Priority | Capability and acceptance |
|---|---|---|
| ME-01 | P0 (Pilot) | Overview dashboard: net product sales, confirmed orders, AOV, low-stock alerts, pending exceptions/RTO/late-capture queue; UTC-stored displayed in merchant timezone with metric definitions. |
| ME-02 | P0 (Pilot) | Product editor: draft/publish/archive lifecycle, attributes, variants/SKUs, descriptions, ClamAV-scanned media, price, weight/dimensions, HSN code, tax class, country of origin, COD eligibility, add-ons, size guide template/override. |
| ME-03 | P0 (Pilot) | Categories (acyclic tree), manual ordered collections, slug uniqueness, publish validation gate. |
| ME-04 | P0 (Pilot) | Inventory console: `on_hand`, `reserved`, `allocated`, `available`, `quarantine`, reasoned manual adjustments, immutable movement ledger, low-stock thresholds. |
| ME-05 | P0 (Pilot) | Order list/detail/search/filter: immutable address/price/tax/addon snapshots, independent payment/COD/shipment/return timelines, sequential invoice & credit-note downloads, permitted transitions only. |
| ME-06 | P0 (Pilot) | Fulfilment workflow: pick/pack, partial shipment creation (including tracked add-on component accounting), courier adapter or manual carrier/tracking entry, delivery/exception/RTO status updates. |
| ME-07 | P0 (Pilot) | Cancellations, returns & refunds: review post-pack cancel requests, approve/reject/receive/inspect returns, restock or quarantine units, trigger equal-price `replacement_order` exchanges, issue idempotent partial/full prepaid or documented COD refunds + credit notes. |
| ME-08 | P0 (Pilot) | Customer directory & privacy queue: tenant-scoped customer list/order history, fulfilment-scoped address access, DPDP export/deletion request handling. |
| ME-09 | P0 (Pilot) | Coupons: percentage, fixed, free-shipping; UTC schedules, caps, product/collection scope, min eligible subtotal, per-customer limits, single-coupon non-stacking policy. |
| ME-10 | P0 (Pilot) | Payments & reconciliation: gateway attempts/transactions, COD collection/remittance tracking (`DUE -> COLLECTED -> RECONCILED`), webhook/reconciliation exception queue, refund audit; zero PAN/CVV display. |
| ME-11 | P0 (Pilot) | Shipping & tax setup: stock location origin address/state/PIN, shipping zones with flat/weight-slab/free-threshold rates, COD PIN/value/custom-item rules, Shiprocket/manual adapter settings, tax registration (`UNREGISTERED`/`REGULAR`/`COMPOSITION`, GSTIN) & tax rules. |
| ME-12 | P0 (Pilot) | Formula-safe sales/inventory/tax CSV exports: filter snapshot, async job generation, short-lived private signed download URL. |
| ME-13 | P0 | Storefront branding & content: logo, accent/font preset (WCAG contrast-validated), navigation, constrained homepage sections, legal/policy pages, draft/signed-preview/publish/rollback revisions. |
| ME-14 | P0 (Pilot) | Staff administration: invite/revoke/role change using fixed `SystemRole` enum + explicit `extra_permissions` overrides; mandatory MFA for privileged roles; last-owner protection; audited changes. |
| ME-15 | P0 (Pilot) | Workspace settings & integrations: legal business info, timezone, fiscal invoice series, payment (`TEST`/`LIVE`) & shipping connection health check + masked credentials, onboarding checklist & isolated test-checkout verification. |
| ME-16 | P0 | SaaS subscription view: current trial/plan, entitlement usage bars, SaaS GST invoices, upgrade/plan change, grace warning, safe restricted mode banner. |
| ME-17 | P1 | Bulk CSV catalog import with dry-run validation, advanced analytics/segmentation, rule-based automatic collections, consent-based marketing/abandonment campaigns, custom RBAC roles, custom email DKIM. |
| ME-18 | P2 | Multi-location inventory, suppliers/POs, POS, advanced automation. |

## 3. Platform administration and onboarding
| ID | Priority | Capability and acceptance |
|---|---|---|
| SA-01 | P0 | Owner verification & idempotent self-serve/assisted tenant provisioning (`platform_idempotency_records`), creating defaults, system memberships, and initial trial/plan grant atomically. |
| SA-02 | P0 (Pilot) | Guided onboarding checklist: business/GST details, stock origin, catalog, policies, shipping, payment (`TEST` test-checkout verification -> `LIVE` switch), domain check, publish gate. |
| SA-03 | P0 | Platform subdomain (`tenants.slug` permanently reserved on archive) & custom domain verification (DNS TXT challenge, On-Demand TLS verification, takeover prevention, disconnect cache purge). |
| SA-04 | P0 | Tenant lifecycle management: list/search/inspect status, suspend/reactivate, restricted mode control, retention-aware offboarding/export with audited reason. |
| SA-05 | P0 | Versioned SaaS plans & entitlements (`plans`, `entitlements`), subscription billing reconciliation (`platform_webhook_events`), SaaS GST billing invoices. |
| SA-06 | P0 | Platform aggregate telemetry: active/trial/past-due/restricted tenants, MRR, churn, failure rates; strictly zero customer PII. |
| SA-07 | P0 (Pilot) | Just-in-time support access (`support_grants` global table): ticket/reason reference, explicit approval, max `60 min` expiry, explicit scope, step-up MFA, visible support banner, full `platform_audit_logs` + tenant audit trail; zero silent impersonation. |
| SA-08 | P0 (Pilot) | Platform operations console: dead-letter outbox replay, failed webhook inspection, domain/TLS health, backup age & job failures. |
| SA-09 | P0 | Tenant compliance export & DPDP retention-aware deletion jobs with approval, manifest, and completion evidence. |
| SA-10 | P1 | Self-serve support portal, merchant announcements, automated dunning UX. |

## 4. Cross-cutting requirements
| ID | Priority | Requirement |
|---|---|---|
| X-01 | P0 (Pilot) | Strict multi-tenant & subject authorization at API controller, service, repository, PostgreSQL RLS, cache key, media storage, and background worker boundaries. |
| X-02 | P0 (Pilot) | Append-only audited mutations in `audit_logs` (tenant) and `platform_audit_logs` (platform) with actor, scope, correlation ID, and secret/PII redaction. |
| X-03 | P0 (Pilot) | Reliable transactional outbox notifications (`platformops`) via verified platform sending domain (`Reply-To` merchant support), event dedupe, retries, and marketing opt-out/unsubscribe. |
| X-04 | P0 (Pilot) | WCAG 2.2 AA accessibility, mobile-first responsive UI, keyboard nav, accessible auth (`3.3.8`), and loading/empty/error/retry states. |
| X-05 | P0 (Pilot) | Server-authoritative paise arithmetic (`BigDecimal`), idempotent financial commands, deterministic sorted inventory locks, and payment/COD reconciliation. |
| X-06 | P0 (Pilot) | GitHub Actions CI, Testcontainers PostgreSQL/Redis integration suites, Spring Modulith verification, SCA/secret/container scans, PITR backups, restore drills, and runbooks. |
| X-07 | P0 (Pilot) | Versioned `/api/v1` REST contracts, RFC 9457 Problem Details, OpenAPI spec + generated TS client, cursor pagination, and request/trace IDs. |

## 5. Permissions matrix (v1 fixed `SystemRole` + explicit `extra_permissions`)
| Permission group | `OWNER` | `MANAGER` | `CATALOG` | `FULFILMENT` | `FINANCE` |
|---|---|---|---|---|---|
| Store settings, tax, gateways, billing | Yes | No | No | No | No |
| Staff administration | Yes | No | No | No | No |
| Catalog, collections, size guides | Yes | Yes | Yes | Read | Read |
| Inventory adjust | Yes | Yes | No | Scoped (`FULFILMENT_ADJUST`) | No |
| Order view | Yes | Yes | No | Scoped | Yes |
| Fulfil / approve cancel / ship | Yes | Yes | No | Fulfil only | No |
| Refund initiation (`REFUND_INITIATE`) | Yes | Explicit Grant | No | No | Yes |
| Finance exports (`FINANCE_EXPORT`) | Yes | Explicit Grant | No | No | Yes |
| Theme publish (`THEME_PUBLISH`) | Yes | Explicit Grant | No | No | No |
| Audit view | Yes | Scoped | No | No | Scoped |

All roles enforce `X-Tenant-Id` membership verification on every call. `OWNER`, `FINANCE`, any `MANAGER` holding `REFUND_INITIATE` or `FINANCE_EXPORT`, and all `platform_users` require mandatory MFA (`MFA_ENROLL_REQUIRED` gate before workspace access).

## 6. Shared quality acceptance
Every P0 capability requires: OpenAPI contract, positive/negative authorization & two-tenant isolation tests, server validation, accessible loading/empty/error/retry UI states, audit logging where privileged, Flyway forward/upgrade compatibility, telemetry, and automated tests. Provider outages degrade to explicit `PENDING` / manual fallback workflows—never fabricated success.
