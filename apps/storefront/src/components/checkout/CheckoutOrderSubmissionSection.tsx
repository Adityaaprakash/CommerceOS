"use client";

import * as React from "react";
import Link from "next/link";
import { Alert, Badge, Button, Text, formatMinorCurrency } from "@commerceos/ui";
import { readMoneyMinor, type CheckoutPaymentMethod } from "../../lib/checkout/checkout-contract";
import type { OrderPlacementErrorSummary } from "../../lib/checkout/checkout-errors";
import type { CheckoutReadinessState } from "../../lib/checkout/checkout-readiness";
import type { LogicalOrderAttempt, OrderSubmissionState } from "../../lib/checkout/order-placement";

export interface CheckoutOrderSubmissionSectionProps {
  readonly submissionState: OrderSubmissionState;
  readonly readiness: CheckoutReadinessState;
  readonly paymentMethod: CheckoutPaymentMethod;
  readonly isQuotePending: boolean;
  readonly isQuoteCurrent: boolean;
  readonly canCalculateQuote: boolean;
  readonly isSubmitting: boolean;
  readonly canPlaceOrder: boolean;
  readonly quoteChangeAckRequired: boolean;
  readonly pendingAmbiguousAttempt: LogicalOrderAttempt | null;
  readonly lastOrderError: OrderPlacementErrorSummary | null;
  readonly onCalculateQuote: () => void;
  readonly onPlaceOrder: () => void;
  readonly onRecoverAmbiguousAttempt: () => void;
  readonly onDiscardAmbiguousAttempt: () => void;
  readonly onRefreshCart: () => void;
}

function stateBadgeTone(state: OrderSubmissionState): "success" | "warning" | "neutral" | "danger" {
  switch (state) {
    case "READY":
    case "ORDER_CREATED":
      return "success";
    case "QUOTE_CHANGED":
    case "OUTCOME_UNKNOWN":
    case "REVALIDATION_REQUIRED":
    case "RECOVERABLE_ERROR":
      return "warning";
    case "TERMINAL_ERROR":
      return "danger";
    default:
      return "neutral";
  }
}

export function CheckoutOrderSubmissionSection({
  submissionState,
  readiness,
  paymentMethod,
  isQuotePending,
  isQuoteCurrent,
  canCalculateQuote,
  isSubmitting,
  canPlaceOrder,
  quoteChangeAckRequired,
  pendingAmbiguousAttempt,
  lastOrderError,
  onCalculateQuote,
  onPlaceOrder,
  onRecoverAmbiguousAttempt,
  onDiscardAmbiguousAttempt,
  onRefreshCart,
}: CheckoutOrderSubmissionSectionProps): React.JSX.Element {
  const handoff = readiness.handoff;
  const primaryOrderLabel = isSubmitting
    ? paymentMethod === "COD"
      ? "Placing COD order…"
      : "Creating prepaid order…"
    : paymentMethod === "COD"
      ? "Place COD order"
      : "Continue to payment";

  return (
    <section
      data-slot="checkout-ready-boundary"
      data-checkout-ready={readiness.status === "READY_FOR_ORDER_SUBMISSION" ? "true" : "false"}
      data-submission-state={submissionState}
      data-quote-id={handoff?.quoteId ?? ""}
      className="space-y-4 rounded-[8px] border border-border bg-surface p-4 sm:p-6"
    >
      <div className="flex flex-wrap items-center justify-between gap-2">
        <div>
          <Text className="text-sm font-semibold text-ink">
            6. Confirm totals &amp; place order
          </Text>
          <Text variant="muted" className="text-xs">
            Authoritative GST, stock reservation, and coupon redemption execute atomically when you
            place the order.
          </Text>
        </div>
        <Badge tone={stateBadgeTone(submissionState)} data-slot="order-submission-state-badge">
          {submissionState}
        </Badge>
      </div>

      {pendingAmbiguousAttempt ? (
        <Alert
          tone="warning"
          title="Order confirmation outcome unverified"
          data-slot="checkout-ambiguous-recovery"
        >
          <p className="text-xs">
            Your previous order submission timed out or lost connectivity before the server response
            arrived. Use safe status verification below before placing a different order so you are
            not charged or reserved twice.
          </p>
          <p className="mt-1 font-mono text-[11px] text-ink-muted">
            Attempt key:{" "}
            {pendingAmbiguousAttempt.idempotencyKey.length > 16
              ? `…${pendingAmbiguousAttempt.idempotencyKey.slice(-12)}`
              : pendingAmbiguousAttempt.idempotencyKey}
          </p>
          <div className="mt-3 flex flex-wrap gap-2">
            <Button
              type="button"
              variant="primary"
              size="sm"
              disabled={isSubmitting}
              onClick={onRecoverAmbiguousAttempt}
              data-slot="checkout-verify-ambiguous-order"
            >
              {isSubmitting ? "Checking order status…" : "Verify order status (safe retry)"}
            </Button>
            <Button
              type="button"
              variant="outline"
              size="sm"
              disabled={isSubmitting}
              onClick={onDiscardAmbiguousAttempt}
              data-slot="checkout-discard-ambiguous-attempt"
            >
              Discard unresolved attempt
            </Button>
          </div>
        </Alert>
      ) : null}

      {lastOrderError && submissionState !== "OUTCOME_UNKNOWN" ? (
        <Alert
          tone={submissionState === "TERMINAL_ERROR" ? "danger" : "warning"}
          title={
            submissionState === "QUOTE_CHANGED"
              ? "Order paused — updated totals require your confirmation"
              : "Order placement could not complete"
          }
          data-slot="checkout-order-error-banner"
        >
          <p className="text-xs">{lastOrderError.message}</p>
          {lastOrderError.violations.length > 0 ? (
            <ul className="mt-1.5 list-disc pl-5 text-xs">
              {lastOrderError.violations.map((v, idx) => (
                <li key={`${v.pointer}-${idx}`}>{v.message}</li>
              ))}
            </ul>
          ) : null}
          {lastOrderError.shouldRefreshCart || lastOrderError.shouldRefreshQuote ? (
            <div className="mt-2.5 flex flex-wrap gap-2">
              {lastOrderError.shouldRefreshQuote ? (
                <Button
                  type="button"
                  variant="outline"
                  size="sm"
                  disabled={!canCalculateQuote || isQuotePending || isSubmitting}
                  onClick={onCalculateQuote}
                  data-slot="checkout-error-refresh-quote"
                >
                  Recalculate quote
                </Button>
              ) : null}
              {lastOrderError.shouldRefreshCart ? (
                <Button
                  type="button"
                  variant="outline"
                  size="sm"
                  disabled={isSubmitting}
                  onClick={onRefreshCart}
                  data-slot="checkout-error-refresh-cart"
                >
                  Refresh bag state
                </Button>
              ) : null}
            </div>
          ) : null}
        </Alert>
      ) : null}

      <div className="flex flex-col gap-3 sm:flex-row sm:items-center">
        <Button
          type="button"
          variant={canPlaceOrder ? "outline" : "primary"}
          size="md"
          disabled={!canCalculateQuote || isSubmitting || Boolean(pendingAmbiguousAttempt)}
          onClick={onCalculateQuote}
          data-slot="checkout-calculate-quote-btn"
          className="min-h-11 sm:flex-1"
        >
          {isQuotePending
            ? "Calculating checkout quote…"
            : isQuoteCurrent
              ? "Recalculate checkout quote"
              : "Calculate checkout quote"}
        </Button>

        <Button
          type="button"
          variant="primary"
          size="md"
          disabled={!canPlaceOrder}
          aria-busy={isSubmitting || undefined}
          onClick={onPlaceOrder}
          data-slot="checkout-place-order-btn"
          className="min-h-11 sm:flex-1"
        >
          {primaryOrderLabel}
        </Button>
      </div>

      {quoteChangeAckRequired ? (
        <Text className="text-xs font-medium text-warning">
          Review the updated quote table above and click Accept updated quote before placing your
          order.
        </Text>
      ) : null}

      {submissionState === "READY" && handoff ? (
        <Alert
          tone="success"
          title={
            handoff.paymentMethod === "COD"
              ? "Ready to place Cash on Delivery order"
              : "Ready to create prepaid order"
          }
          data-slot="checkout-order-ready-summary"
        >
          <p className="text-xs">
            Quote <span className="font-mono">{handoff.quoteId}</span> locked for Cart v
            {handoff.cartVersion} — Total payable:{" "}
            <span className="font-semibold">
              {formatMinorCurrency(readMoneyMinor(handoff.expectedGrandTotal), "INR")}
            </span>{" "}
            {handoff.paymentMethod === "COD"
              ? "(collected on delivery; no online payment initiated)."
              : "(creates pending prepaid order before opening Razorpay Checkout)."}
          </p>
        </Alert>
      ) : null}

      <div>
        <Link
          href="/cart"
          prefetch={false}
          className="text-xs font-medium text-accent-ink underline underline-offset-4"
        >
          Return to shopping bag
        </Link>
      </div>
    </section>
  );
}
