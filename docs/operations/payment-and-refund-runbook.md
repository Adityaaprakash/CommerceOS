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
