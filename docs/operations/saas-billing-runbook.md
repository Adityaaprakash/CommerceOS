# CommerceOS — SaaS Billing Operations Runbook (Phase 10D)

Last updated: `2027-01-01` | Applies to: `platformops` SaaS billing (`V067`–`V070`) & `/billing` merchant workspace

> [!IMPORTANT]
> **Commercial & statutory boundaries preserved:**
>
> - Platform SaaS billing is **strictly isolated** from merchant commerce payments (`payments`, `payment_connections`, `payment_attempts`, `orders`, `invoices`, `credit_notes`).
> - Runtime entitlement enforcement remains fail-closed (`FailClosedEntitlementChecker` → `BLOCKED_BY_PENDING_PHASE_10E`) until Phase `10E`.
> - Plan rates (`₹799`/`₹1,499`/`₹2,999` provisional) await commercial validation (`R-02`).
> - SaaS B2B GST invoicing (`billing_invoices`) uses safe provisional defaults (`seller-gstin: ""`, `sac-code: ""`, `default-tax-rate-bps: 0`, `provisional: true`) pending Chartered Accountant statutory review (`R-05`).
> - No live Razorpay credentials or real recurring debits are active (`REAL_RAZORPAY_TEST_VERIFICATION_PENDING`).

---

## 1. Architecture Overview

| Component                                         | Responsibility                                                                                                                                                                       | Isolation                                           |
| ------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ | --------------------------------------------------- |
| `public.plans` (`V067`)                           | Global versioned plan catalog (`MONTHLY`/`ANNUAL`, `trial_eligible`, `pricing_provisional`)                                                                                          | Read-only to `app_runtime`                          |
| `public.subscriptions` (`V067`, `V070`)           | Authoritative tenant lifecycle (`TRIALING`, `PENDING_AUTHORIZATION`, `ACTIVE`, `PAST_DUE`, `PAUSED`, `CANCELLED`, `EXPIRED`), mandate status, pre-debit schedule, grace/retry fields | Tenant `FORCE RLS`, single effective row per tenant |
| `public.subscription_terms_history` (`V067`)      | Append-only immutable snapshots of plan pricing & lifecycle transitions                                                                                                              | Tenant `FORCE RLS`, `SELECT, INSERT` only           |
| `public.subscription_billing_operations` (`V068`) | Idempotent initiation lease tracking (`INITIATING`, `AWAITING_AUTHORIZATION`, `CONFIRMED`, `REJECTED`, `OUTCOME_UNKNOWN`, `RECONCILIATION_REQUIRED`)                                 | Tenant `FORCE RLS`, single active op per tenant     |
| `public.platform_webhook_events` (`V069`)         | Global platform webhook inbox with HMAC-SHA256 verification, payload envelope encryption, deduplication, and lease-fenced processing                                                 | Global table (no `tenant_id` accepted from caller)  |
| `public.platform_invoice_sequences` (`V070`)      | Separate `Asia/Kolkata` April–March (`FYyy-yy`) B2B invoice numbering sequence                                                                                                       | Global, `SELECT, INSERT, UPDATE` only               |
| `public.billing_invoices` (`V070`)                | Immutable B2B SaaS invoice snapshots + column-level `UPDATE (object_key)` for one-time private PDF attachment                                                                        | Tenant `FORCE RLS`, immutability trigger            |

---

## 2. Webhook Endpoint & Verification

- **Endpoint:** `POST /api/v1/webhooks/platform/razorpay` (dedicated platform billing endpoint — completely separate from merchant commerce webhooks).
- **Security controls:**
  - Rejects `X-Tenant-Id` header with HTTP `403`.
  - Rejects oversized payloads with HTTP `413`.
  - Verifies raw request body HMAC-SHA256 signature in constant time against platform webhook secret (supports key rotation grace window). Cross-direction merchant/platform secret reuse is rejected.
  - Resolves tenant exclusively via `SECURITY DEFINER` `public.resolve_subscription_by_external_id(...)` owned by `rls_lookup_owner` — forged `notes.tenant_id` payloads are ignored.
  - Persists payloads encrypted via AES-256-GCM envelope codec.
  - Deduplicates concurrent deliveries and fences stale workers with lease generations.
- **Activation invariant:** Browser redirects or `/billing` UI actions **never** activate a subscription. Only verified webhook events or authoritative out-of-TX reconciliation transition state to `ACTIVE`.

---

## 3. Handling `OUTCOME_UNKNOWN`, `RECONCILIATION_REQUIRED` & `PAST_DUE`

1. **Why blind retries are forbidden:** Razorpay `POST /v1/subscriptions` has no client idempotency key header. When an outbound call times out or returns an ambiguous response, the operation transitions to `OUTCOME_UNKNOWN` and the UI locks all plan-change buttons.
2. **Safe resolution path:**
   - Automatic: `WorkerPlatformBillingScheduler` periodically runs `PlatformBillingReconciliationService.reconcileTenantOperations(...)` strictly outside ambient database transactions.
   - Owner-triggered: In `/billing`, select **Check provider status** (`POST /api/v1/merchant/subscription/recover`, requires `OWNER` + fresh MFA step-up). This also reconciles `PAST_DUE` / `PAUSED` subscriptions even after the initial initiation operation is already `CONFIRMED`.
3. **Grace periods & bounded retries:**
   - `subscription.pending` / `subscription.halted` transition `ACTIVE -> PAST_DUE` and set `grace_end = max(period_end, db_now) + graceDays` (default `7` days).
   - Duplicate failure events preserve original `grace_end` via `COALESCE` (never extend grace indefinitely).
   - Exponential retry timestamps are bounded between `24h` and `72h`.
   - Once `grace_end <= db_now`, reconciliation transitions `PAST_DUE -> EXPIRED` and emits `billing.grace_expired` to the outbox.

---

## 4. RBI e-Mandate & Pre-Debit Lifecycle

- `subscription.authenticated` sets `mandate_status = AUTHORIZED` without prematurely activating paid access.
- Razorpay has no standalone "pre-debit alert" webhook; banks/Razorpay send RBI 24-hour pre-debit notices natively.
- Within the configured lead window (`pre-debit-lead-hours: 24`), CommerceOS marks due renewals `pre_debit_status = QUEUED` (never falsely `NOTIFIED_PROVIDER`) and emits `billing.pre_debit_due`.
- **AFA threshold:** Recurring charges exceeding **₹15,000.00** (`1_500_000` paise) set `preDebitRequiresAfa = true` and surface an explicit RBI OTP/AFA notice on `/billing`.

---

## 5. Provisional B2B GST Invoices & Private PDF Storage

- Issued idempotently on confirmed paid events (`external_invoice_id` + cycle uniqueness) inside the caller transaction; PDF upload runs strictly outside the DB transaction to private `StorageBucketPurpose.INVOICES` (`saas-billing/{tenantId}/{invoiceId}.pdf`).
- `billing_invoices` rows cannot be deleted or financially mutated (trigger `trg_billing_invoices_immutable` + column-level `UPDATE (object_key)` grant blocking overwrites once attached).
- Downloads (`GET /api/v1/merchant/subscription/invoices/{invoiceId}/download`) require `OWNER` (`BILLING_MANAGE`) and return a `5`-minute private presigned URL; cross-tenant IDOR returns `404`.
- All unconfigured seller details render `"PROVISIONAL DOCUMENT - PENDING CA/GST STATUTORY REVIEW (R-05)"`. Do not populate fabricated GSTINs or SAC codes in production configs.

---

## 6. Operational Checks & Environment Flags

- Safe non-live default: `commerceos.billing.enabled=false` (keeps platform Razorpay adapter disabled and avoids outbound provider calls).
- Required before live billing launch (separate approvals):
  1. Complete `R-02` commercial pricing sign-off and `R-03` Razorpay platform/e-mandate approval.
  2. Complete `R-05` CA/GST review and configure verified seller GSTIN, state code, SAC code, and tax rate bps (`provisional: false`).
  3. Complete `REAL_RAZORPAY_TEST_VERIFICATION_PENDING` in an isolated Razorpay TEST account.
  4. Complete `REAL_NOTIFICATION_SENDER_VERIFICATION_PENDING` (`EMAIL-01`) so billing outbox notifications deliver reliably.
  5. Complete Phase `10E` to replace `FailClosedEntitlementChecker`.
