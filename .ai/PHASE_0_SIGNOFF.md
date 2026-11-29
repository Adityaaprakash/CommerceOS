# CommerceOS — Phase 0 Sign-Off & Remediation Ledger

Date: 2026-11-29 | Baseline: `v0.2` (**Owner Approved**) | Audit Scope: All 13 `.ai/` specs + `.gitignore` / `.gitattributes` + Local Workstation Environment

---

## 1. Phase 0 Resolution Ledger

### Critical Issues (`C-01` – `C-06`)
| ID | Summary | Status | Evidence / Updated Docs |
|---|---|---|---|
| C-01 | Global `users` table leaked cross-brand shopper accounts & DPDP deletes | **RESOLVED** | `ADR-003`; tenant-scoped `shopper_identities`, global `merchant_users`, separate `platform_users` in [DATABASE_DESIGN.md](./DATABASE_DESIGN.md), [BUSINESS_RULES.md](./BUSINESS_RULES.md), [SECURITY_ARCHITECTURE.md](./SECURITY_ARCHITECTURE.md) |
| C-02 | Missing global platform tables & pre-tenant RLS lookup contradictions (`BYPASSRLS`/`autocommit`) | **RESOLVED** | `ADR-002`; added `platform_audit_logs`, `platform_webhook_events`, `platform_outbox_events`, `platform_idempotency_records`, `support_grants (G)`, `SECURITY DEFINER` lookups (`SET search_path = pg_catalog, public`), active-TX guard in [DATABASE_DESIGN.md](./DATABASE_DESIGN.md) |
| C-03 | Missing add-on component stock, COD status, partial/COD refunds, `order_items` qty cols, `exchanges` FK conflict, order RTO state | **RESOLVED** | Added `order_item_addons`, `cod_collections`, `refund_items`, nullable `refunds.transaction_id`, `allocated_qty`/`replacement_qty`/`refunded_qty`, linked `replacement_orders`, `RTO_RETURNED` in [DATABASE_DESIGN.md](./DATABASE_DESIGN.md) & [BUSINESS_RULES.md](./BUSINESS_RULES.md) |
| C-04 | Checkout/retry/late-capture/coupon/patch lock concurrency races | **RESOLVED** | `ADR-006`, `ADR-011`; unified sorted `ORDER BY id FOR UPDATE`, `INITIATING` lease + `GET /v1/orders?receipt=...` reconcile, retry hold guard/extension, audited `overage_flag` late capture in [BUSINESS_RULES.md](./BUSINESS_RULES.md) & [SYSTEM_ARCHITECTURE.md](./SYSTEM_ARCHITECTURE.md) |
| C-05 | `Path=/api` broke SSR auth; `SameSite=Lax` + `Origin` broke gateway `POST` callbacks; unsigned SSR forwarding | **RESOLVED** | `ADR-004`; `Path=/` host-only cookies, `POST` callback -> `303 GET /checkout/confirmation`, HMAC `X-Internal-Tenant-Host` in [SYSTEM_ARCHITECTURE.md](./SYSTEM_ARCHITECTURE.md) & [SECURITY_ARCHITECTURE.md](./SECURITY_ARCHITECTURE.md) |
| C-06 | Shiprocket webhooks use `x-api-key` rather than raw-body HMAC; `shipping_connections` lacked secret col | **RESOLVED** | `ADR-005`; provider-specific `WebhookAuthenticator` + `encrypted_webhook_secret` + API confirmation in [SECURITY_ARCHITECTURE.md](./SECURITY_ARCHITECTURE.md) & [DATABASE_DESIGN.md](./DATABASE_DESIGN.md) |

### High & Medium-Priority Issues (`H-01`–`H-07`, `M-01`–`M-07`)
| ID | Summary | Status | Evidence / Notes |
|---|---|---|---|
| H-01 | GST registration type, origin PIN/state, `tax_rules`, HSN, `country_of_origin`, credit notes, dispatch invoice timing | **RESOLVED** *(CA review open `R-05`)* | `ADR-009`; schema & rules updated; India CA validation remains commercial gate |
| H-02 | `border-strong` WCAG 3:1 fail (`2.45:1`), accent contrast, WCAG `2.4.11`/`3.3.8` | **RESOLVED** | `ADR-016`; `#85858E` verified `3.33:1–3.66:1` across all 7 backgrounds in [DESIGN_SYSTEM.md](./DESIGN_SYSTEM.md) |
| H-03 | Roadmap missing `customers`, early `email`/`audit`, `storefront_config`, `plans`, `1D` CI gate | **RESOLVED** | All 56 phases (`1A`–`11E` + `10P`) specify 9 gate fields with acyclic deps in [DEVELOPMENT_ROADMAP.md](./DEVELOPMENT_ROADMAP.md) |
| H-04 | Onboarding test-checkout vs prod fake-adapter prohibition | **RESOLVED** | `payment_connections.mode` (`TEST`/`LIVE`) + `orders.is_test` separated from banned mock adapters ([CODING_STANDARDS.md](./CODING_STANDARDS.md)) |
| H-05 | Missing CSRF endpoint, `MFA_ENROLL_REQUIRED`, step-up threshold, `sessions` cols | **RESOLVED** | Added columns & `/auth/csrf`, `/auth/mfa/step-up`, `>= ₹5,000` step-up threshold ([API_STANDARDS.md](./API_STANDARDS.md)) |
| H-06 | Multi-instance Next.js cache divergence & custom-domain On-Demand TLS | **RESOLVED** | `cache: 'no-store'` + Redis/CDN invalidation + `/internal/domains/tls-eligible` ([SYSTEM_ARCHITECTURE.md](./SYSTEM_ARCHITECTURE.md)) |
| H-07 | Malware scanner & image derivative pipeline | **RESOLVED** | `ADR-013`; MinIO + ClamAV local/CI + TwelveMonkeys/S3 production pipeline |
| M-01 | Guest tracking URL token leak, guest returns, guest DPDP requests | **RESOLVED** | `POST /track/exchange-token` -> `HttpOnly` cookie, OTP verify, guest email `privacy_requests` |
| M-02 | Missing `search_vector` & partial prefix autocomplete | **RESOLVED** | `products.search_vector` GIN + `pg_trgm` GIN on published title & SKU |
| M-03 | Print BiDi/emoji/`00–99` validation & cart `PATCH` collision | **RESOLVED** | `NFC`, BiDi reject, `^[0-9]{1,2}$` string, quantity-only `PATCH /cart/items/{id}` |
| M-04 | Weight-slab shipping, recipient phone, COD fee, partial coupon refund rule | **RESOLVED** | `recipient_name`/`phone`, `rate_rules`/`cod_rules jsonb`, `cod_fee_paise`, pro-rata retention |
| M-05 | Transactional email DMARC/SPF deliverability on unverified merchant domains | **RESOLVED** | `ADR-013`; verified platform sender domain + merchant `Reply-To` |
| M-06 | Table bloat & multi-pod cron collisions | **RESOLVED** | `worker` vs `api` profiles + retention purge workers |
| M-07 | Multi-tab workspace collisions & 20-module cycle risks | **RESOLVED** | `ADR-001`, `ADR-004`; `X-Tenant-Id` header + 11-module DAG |

---

## 2. Local Technical & Workstation Closure Verification (`2026-11-29`)

| Gate | Observed Verification Result | Status |
|---|---|---|
| **13 `.ai/` documents & ADRs (`ADR-001..016`)** | All 13 files present, owner-approved (`v0.2`), portable relative links verified, zero secrets/machine paths | **PASS** |
| **Java 21 LTS Install & Alignment** | Installed Eclipse Temurin `21.0.13.102` (`C:\Program Files\Eclipse Adoptium\jdk-21.0.13.10002-hotspot`); JDK 17/22/25 preserved; `User JAVA_HOME` & `User PATH` updated; fresh child shell reading Registry env verified `java 21.0.13.1`, `javac 21.0.13.1`, `mvn 3.9.16 (JDK 21.0.13.1)` | **PASS** *(restart already-open IDE to drop stale parent process env)* |
| **Node.js, pnpm & Maven** | `node v22.18.0`, `npm 10.9.3`, `pnpm 11.28.6`, `mvn 3.9.16` | **PASS** |
| **Docker Engine & Smoke Test** | `docker desktop start --timeout 90` booted Docker Desktop `4.99.0` / Engine `29.9.3` (`linux` / `overlayfs`); `docker run --rm hello-world` passed (`Hello from Docker!`) | **PASS** *(launch Docker Desktop via Windows UI for persistent daemon outside ephemeral runner)* |
| **Git Initialization & Ignore Rules** | `git init -b main`, `origin` = `https://github.com/Adityaaprakash/CommerceOS.git`, author `Adityaaprakash`, `.gitignore`/`.gitattributes` tested via `git check-ignore`, zero Phase 1 code created | **PASS** |

---

## 3. Unexecuted Validation & Commercial Gates (Explicitly Still Open)
- **Implementation verification gates (not yet run; no Phase 1 code exists):** Spring Boot 4.x starter compatibility build (`1A`), runtime PostgreSQL RLS & pool-reuse isolation suite (`2B`/`2D`), concurrency load & `k6` benchmarks (`4B`/`11B`), full Playwright/axe WCAG 2.2 AA implementation audit (`8G`/`11D`), PITR DR restore drill (`11C`).
- **Commercial & legal gates (provisional until validated):** Merchant discovery interviews (`R-02`), India CA/legal GST & DPDP sign-off (`R-05`), Razorpay merchant/OAuth & RBI e-mandate approval (`R-03`), Shiprocket contract terms (`R-04`), trademark/domain clearance (`R-01`, `R-10`), production Indian hosting budget (`R-07`).

---

## 4. Phase 0 Verdict & Phase 1A Entry Gate

**`PHASE 0 TECHNICALLY ACCEPTED — READY FOR INITIAL GITHUB CHECKPOINT`**

**Mandatory actions before starting Phase 1A:**
1. Commit and push the Phase 0 baseline (`.ai/`, `.gitignore`, `.gitattributes`) to `https://github.com/Adityaaprakash/CommerceOS.git` (`main`).
2. Restart Antigravity IDE (or open a fresh terminal) so its inherited process environment uses `Java 21.0.13.1` by default, and start **Docker Desktop** from the Windows Start Menu so the engine persists across commands.
3. Explicitly kick off **Phase 1A** on a dedicated feature branch (`feature/phase-1a-foundation`).
