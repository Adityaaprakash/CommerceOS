# CommerceOS Payment Webhook, Capture, Reconciliation & Exception Refund Operations Runbook

Scope: Phase 6C (`6C.1`–`6C.6`) Razorpay payment webhook ingestion, two-stage capture settlement, `ADR-011` late-capture recovery, durable payment/refund reconciliation, and automatic exception refunds.

---

## 1. Operational Safety Prohibitions (Mandatory)

1. **Never issue a manual duplicate refund on Razorpay Dashboard or via API** when a refund record is in `SUBMITTED` (`PROVIDER_PENDING`, `TIMEOUT_AMBIGUOUS`, `LOCAL_PERSIST_FAILED`, or `RECONCILIATION_FAILED`) or `REQUESTED` (`IN_PROGRESS`). Wait for read-only reconciliation (`GET /v1/payments/{payment_id}/refunds` matching `provider_receipt = rf_<uuid32>`) or inspect Razorpay Dashboard by `provider_payment_id` and `provider_receipt` first.
2. **Never directly mutate or delete financial rows** (`public.orders`, `public.payment_attempts`, `public.payment_transactions`, `public.refunds`, `public.webhook_events`) in PostgreSQL as a routine recovery procedure. Runtime DB role `app_runtime` deliberately lacks `DELETE`, `TRUNCATE`, and `BYPASSRLS`.
3. **Never switch or substitute merchant `external_account_id` credentials** to reconcile an older payment or refund. Each obligation is pinned to its originating `connection_id`, `mode` (`TEST`/`LIVE`), and `expected_external_account_id`.

---

## 2. Webhook Ingestion & Secret Rotation (`6C.1`)

- **Endpoint:** `POST /api/v1/webhooks/commerce-payments/{connectionRef}` (`PaymentWebhookController`, 256 KiB payload limit, rejects client-supplied `X-Tenant-Id`).
- **Authentication:** `rls_lookup_owner SECURITY DEFINER` `resolve_payment_connection_by_ref` resolves tenant/connection/account cleanly; raw request bytes are verified in constant time against `X-Razorpay-Signature` before JSON parsing; `account_id` must match connected `external_account_id`.
- **Supported Events (`webhook_events`):** `payment.authorized`, `payment.captured`, `payment.failed`, `order.paid`, `refund.created`, `refund.processed`, `refund.failed`, `refund.speed_changed`.
- **Secret Rotation Grace Window:**
  - Rotating a webhook secret via `PUT /api/v1/merchant/integrations/payments` (with `If-Match`) retains the previous encrypted secret for `24h` (`previous_webhook_secret_expires_at`).
  - Events signed with the previous secret inside the grace window are accepted and logged; expired historical secrets fail with `401` and emit `PAYMENT_WEBHOOK_SIGNATURE_REJECTED` audit entries.
  - Replay of identical `X-Razorpay-Event-Id` returns `200 OK` (`duplicate: true`); differing payload triggers `409 IDEMPOTENCY_CONFLICT` and sets `conflict_detected = true` on `webhook_events`.
- **Operator Triage:**
  - Check backlog gauges `commerceos.payments.reconciliation.backlog.webhooks` and `commerceos.payments.reconciliation.oldest_webhook_age_seconds`.
  - If `webhook_events` accumulate `FAILED` rows, inspect `last_error` (never stores raw PAN/secrets) and check `PAYMENT_WEBHOOK_*` tenant audit logs.

---

## 3. Two-Stage Capture Confirmation & Captured-but-Unprocessed Healing (`6C.2`)

- **Stage 1 (`REQUIRES_NEW`):** `PaymentCaptureProcessor` persists a normalized `payment_transactions` row (`PENDING_PROCESSING`) before commercial mutations so DB rollbacks never lose proof of captured funds.
- **Stage 2:** Arbitrates single-order funding via partial unique index `uk_payment_transactions_single_order_funding`:
  - First eligible capture settles inventory + coupons atomically (`OrderConfirmationService`) and transitions to `CONFIRMED_ORDER` or `LATE_CAPTURE_RECOVERED`.
  - Distinct second capture for an already funded order transitions to `DUPLICATE_EXCESS_CAPTURE` (`orders.exception_flag = true`) and atomically inserts a `refunds(REQUESTED)` obligation for that excess `provider_payment_id` only (`pay_1` remains confirmed and untouched).
  - Pre-existing Phase 6B `CAPTURED` attempts with pending orders are healed automatically on verification replay or reconciliation sweep.
- **Stalled `PENDING_PROCESSING` Transactions:**
  - Claimed automatically by `PaymentReconciliationService` using `FOR UPDATE SKIP LOCKED` + `lease_generation` fencing.
  - Monitor gauge `commerceos.payments.reconciliation.backlog.pending_transactions`.

---

## 4. `ADR-011` Late-Capture Recovery & Audited Coupon Overage (`6C.4`)

- **Recoverable Late Capture:** When a capture arrives after reservation expiry (`EXPIRED`), `InventoryReservationService.recoverAndAllocateForLateCapture` atomically locks required base and component SKUs in sorted `inventory_id` order (`BR-INV-02`). If `AVAILABLE` stock covers all lines at the original captured price, the order is restored (`CONFIRMED`) and `CouponReservationService.redeemForLateCapture` records any exceeded cap via `overage_redeemed_count` and audit `COUPON_LATE_CAPTURE_OVERAGE` (normal checkout cap enforcement remains strict).
- **Unrecoverable Late Capture:** If any base SKU or add-on component lacks `AVAILABLE` stock (or order reached `CANCELLED`/`RTO_RETURNED`), inventory/coupon changes roll back cleanly, `orders.exception_flag = true` is persisted, the transaction enters `REFUND_REQUIRED`, and an irreversible `refunds(REQUESTED)` obligation is created. Subsequent restocks never re-confirm an already routed `REFUND_REQUIRED` payment.

---

## 5. Automatic Exception Refunds & Ambiguity Recovery (`6C.5`)

### Eligible Automatic Refund Scope

- Only `initiated_by = 'SYSTEM_CAPTURE_PROCESSOR'`, `refund_channel = 'GATEWAY'`, `execution_stage = 'PENDING_CLAIM'`, and approved exception `reason_code`s (`LATE_CAPTURE_INSUFFICIENT_STOCK`, `EXCESS_DUPLICATE_CAPTURE`, `ORDER_ALREADY_CONFIRMED_EXCESS_CAPTURE`, currency/account/mode/amount mismatch, or ineligible order capture) are auto-executed by `RefundExecutionService`.
- Cumulative balance guard (`RefundCommitmentService`) acquires `SELECT ... FOR UPDATE` on `payment_transactions` and requires `REQUESTED + SUBMITTED + SUCCEEDED + uncertain FAILED <= tx.amount_paise` across all paths.

### Two-Phase Durable Execution & Crash Recovery

1. **Transaction A (Claim):** `FOR UPDATE SKIP LOCKED` claims `PENDING_CLAIM` obligations, persists deterministic `provider_receipt = rf_<uuid32>`, flips `execution_stage = 'IN_PROGRESS'`, validates cumulative balance and connection account/mode, decrypts credentials, and closes TX.
2. **External Call (No DB TX):** `POST /v1/payments/{payment_id}/refund` (`speed = "normal"`, Basic Auth, `Redirect.NEVER`, zero automatic POST retry).
3. **Transaction B (Lease-Fenced Outcome):**
   - `processed` -> `SUCCEEDED` (`COMPLETED`).
   - `pending` / `created` -> `SUBMITTED` (`PROVIDER_PENDING`).
   - HTTP timeout / `5xx` / `408` / `429` / response mismatch -> `SUBMITTED` (`RECONCILIATION_REQUIRED`, `TIMEOUT_AMBIGUOUS`).
   - Local DB failure after provider returned `Created` -> best-effort `SUBMITTED` (`LOCAL_PERSIST_FAILED`); even if crash occurs mid-flight, expired `IN_PROGRESS` claims route strictly through read-only `GET` recovery and never issue a second `POST /refund`.

### Worker Scheduling (`worker` Profile)

- `WorkerPaymentReconciliationScheduler` (`@Profile("worker")`, default interval `300000` ms / `5 min` within roadmap `5–15 min` window, bounded per-cycle tenant cursor rotation across `ACTIVE`, `RESTRICTED`, `SUSPENDED`, and `ARCHIVED` tenants).
- **Restricted Tenant Continuity:** Customer exception refunds continue executing and reconciling normally while the tenant is in `RESTRICTED` mode without permitting new sales/checkout mutations.

### Operator Escalation Workflow (`exception_required = true` / `MANUAL_REVIEW_REQUIRED`)

Inspectable safely by `OWNER`, `FINANCE`, or `MANAGER` (`ORDER_VIEW`) via `GET /api/v1/merchant/payments/orders/{orderId}` and `GET /api/v1/merchant/refunds` (blocked for `FULFILMENT`/`CATALOG`; excludes secrets, encryption metadata, and lease internals):

1. **`TIMEOUT_AMBIGUOUS` / `LOCAL_PERSIST_FAILED` / `RECONCILIATION_FAILED` (after `maxAttempts` exhausted):** Search Razorpay Dashboard by `providerPaymentId` and match exact refund `receipt` (`rf_<uuid32>`). Never initiate another refund unless Razorpay confirms zero matching refunds exist for that `provider_receipt` and `provider_payment_id`.
2. **`AMBIGUOUS_MULTIPLE_MATCHES`:** Provider listed `> 1` refunds matching the same correlation; reconcile manually with Razorpay Support using `providerPaymentId` and listed `providerRefundId`s before accounting adjustments.
3. **`CONFLICTING_TERMINAL_STATE`:** E.g., provider delivered `refund.failed` after `SUCCEEDED` (`processed`), or amount/currency/payment ID mismatched. Verify authoritative settlement ledger on Razorpay before taking corrective accounting action.
4. **`EXTERNAL_REFUND_OBSERVED` / `EXTERNAL_REFUND_EXCEEDS_BALANCE`:** A refund created directly in Razorpay Dashboard reduced or exhausted remaining refundable balance; the system automatically subtracts observed external refunds from remaining balance to prevent over-refunding. Verify against merchant operational records.
5. **Credential Rotation / Historical Connection Disabled:** If credentials fail authentication (`401`/`403`) or historical connection was rotated without active keys for an old account, have workspace `OWNER` verify/restore valid API credentials for the matching `external_account_id` and `mode` (`TEST` vs `LIVE`).

### Key Metrics (`Micrometer`)

- `commerceos.payments.reconciliation.backlog.webhooks|pending_transactions|unresolved_attempts`
- `commerceos.payments.refunds.backlog.requested|submitted_pending|ambiguous|exceptions`
- `commerceos.payments.refunds.oldest_unresolved_age_seconds`
- `commerceos.payments.refunds.operations` (`stage`, `outcome`) & `commerceos.payments.refund.outcomes` (`outcome`)

---

## 6. Cash on Delivery (`COD`) Operations, Collection & Reconciliation (`6D`)

### Safety Rules & Non-Mutation Invariants

- **Never fabricate or backdate cash collection or remittance entries**, and **never directly edit/delete** `public.cod_collections` or `public.orders` in PostgreSQL (`app_runtime` holds `SELECT, INSERT, UPDATE` only — zero `DELETE`/`TRUNCATE`/`BYPASSRLS`).
- **Confirmed-Order Financial Truth:** Confirmed `COD` orders always have an initial `cod_collections(status = 'DUE')` row matching `orders.grand_total_paise` (`expected_amount_paise == orders.grand_total_paise`, `currency == 'INR'`) and zero `payment_attempts` rows.
- **No Unaudited `DUE -> RECONCILED` Shortcuts:** Remittance reconciliation requires valid physical/carrier cash collection first (`DUE -> COLLECTED -> RECONCILED`). Attempting to reconcile a `DUE`, `FAILED`, or `RETURNED` order is rejected cleanly with `409 Conflict`.

### COD Eligibility Troubleshooting (`CheckoutQuote` / `POST /api/v1/checkout/orders`)

When a shopper reports COD unavailability at quote or order placement, inspect store/zone/catalog configuration rather than bypassing policy checks:

1. `COD_STORE_DISABLED`: Tenant `tenant_settings.cod_enabled` is `false`.
2. `COD_ZONE_DISABLED`: Destination postal code's matched `shipping_zones.cod_rules.enabled` is not `true` (or zone is inactive/unserviceable).
3. `COD_BELOW_MINIMUM` / `COD_ABOVE_MAXIMUM`: Cart merchandise total plus net shipping fee (excluding COD surcharge and taxes) falls outside `cod_rules.minimumPaise` / `cod_rules.maximumPaise`.
4. `COD_CUSTOM_ITEMS_NOT_ALLOWED`: Cart contains personal/custom add-ons (`TEXT`/`NUMBER` add-ons) while `cod_rules.allowCustomItems = false`.
5. `COD_PRODUCT_NOT_ELIGIBLE`: One or more catalog `products.cod_allowed` flags in the cart are `false`.
6. **Payment-Method Substitution Guard:** Quotes lock `paymentMethod` (`PREPAID` vs `COD`); submitting an order with a different payment method triggers `409 QUOTE_CHANGED` and requires generating a fresh quote.

### Merchant COD RBAC, Step-Up MFA & Restricted Tenant Behavior

- `POST /api/v1/merchant/orders/{orderId}/cod-collect`: Requires `WorkspacePermission.ORDER_VIEW` (`OWNER`, `FINANCE`, or `MANAGER`) + fresh step-up MFA (`<= 10m`). Updates `DUE -> COLLECTED` idempotently (`Idempotency-Key`, 7-day DB TTL). Rejects non-INR currency, missing `collectedAmountPaise != expectedAmountPaise`, control characters in courier/collector metadata, or timestamps `> dbNow + 300s`.
- `POST /api/v1/merchant/orders/{orderId}/cod-reconcile`: Requires stricter `WorkspacePermission.FINANCE_EXPORT` (`OWNER`, `FINANCE`, or a `MANAGER` explicitly granted `FINANCE_EXPORT`) + fresh step-up MFA. Transitions `COLLECTED -> RECONCILED`, requires `reconciledAmountPaise == collectedAmountPaise` (`<=` also equals expected COD total) and courier/gateway `remittanceRef` (`1..128` chars), and rejects plain `MANAGER` (`403 FORBIDDEN`) or platform support grants (`403 AUDIENCE_MISMATCH`).
- `GET /api/v1/merchant/orders/{orderId}/cod-collection`, `GET /api/v1/merchant/cod-collections`, and `GET /api/v1/merchant/payments/orders/{orderId}` (`codCollection` summary): Require `ORDER_VIEW` (`OWNER`, `FINANCE`, `MANAGER`); denied for `FULFILMENT` and `CATALOG` (`FULFILMENT` retains commercial order view without COD financial settlement metadata).
- **Restricted Tenant Continuity:** Workspaces in `RESTRICTED` status block new checkout/sales while still allowing authorized merchant staff to record collections and reconcile existing confirmed `COD` orders (`SUSPENDED`/`ARCHIVED` remain blocked).

### Failure, Duplicate & Terminal State Recovery

1. **Duplicate / Conflicting Calls:** Replaying an identical request with the same `Idempotency-Key` returns the original result without double-recording ledger state or audit/outbox emissions; reusing the same `Idempotency-Key` with different amount/courier/remittance fields returns `409 IDEMPOTENCY_CONFLICT`. Concurrent identical calls serialize safely behind `pg_advisory_xact_lock`.
2. **Failed / Returned Delivery (`FAILED`, `RETURNED`):** Failed customer cash collection or RTO return transitions (`DUE -> FAILED`, `COLLECTED -> RETURNED`, `DUE -> RETURNED`, `FAILED -> RETURNED`) are reserved for delivery/return lifecycle transitions (`CodCollectionPort`) and permanently block subsequent remittance reconciliation until resolved via Phase 7 return/fulfilment workflows.
