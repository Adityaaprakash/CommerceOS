"use client";

import * as React from "react";
import { Alert, Badge, Button, Text, formatMinorCurrency } from "@commerceos/ui";
import type {
  CheckoutQuoteResponse,
  QuoteDeltaComparison,
} from "../../lib/checkout/checkout-contract";
import type { CheckoutReadinessStatus } from "../../lib/checkout/checkout-readiness";

export interface CheckoutQuoteStatusProps {
  readonly status: CheckoutReadinessStatus;
  readonly quote: CheckoutQuoteResponse | null;
  readonly quoteDelta: QuoteDeltaComparison | null;
  readonly blockingReason: string | null;
  readonly isQuotePending: boolean;
  readonly canCalculateQuote: boolean;
  readonly nowMs: number;
  readonly onRefreshQuote: () => void;
  readonly onDismissDelta?: () => void;
}

function formatRemainingWindow(expiresAtIso: string | undefined, nowMs: number): string | null {
  if (!expiresAtIso) {
    return null;
  }
  const expiresMs = Date.parse(expiresAtIso);
  if (Number.isNaN(expiresMs)) {
    return null;
  }
  const remainingSec = Math.max(0, Math.floor((expiresMs - nowMs) / 1000));
  const mins = Math.floor(remainingSec / 60);
  const secs = remainingSec % 60;
  return `${mins}m ${String(secs).padStart(2, "0")}s`;
}

export function CheckoutQuoteStatus({
  status,
  quote,
  quoteDelta,
  blockingReason,
  isQuotePending,
  canCalculateQuote,
  nowMs,
  onRefreshQuote,
  onDismissDelta,
}: CheckoutQuoteStatusProps): React.JSX.Element {
  const remaining =
    status === "READY_FOR_ORDER_SUBMISSION" ? formatRemainingWindow(quote?.expiresAt, nowMs) : null;

  return (
    <div className="space-y-3" data-slot="checkout-quote-status">
      {quoteDelta ? (
        <Alert
          tone="warning"
          title="Quote totals updated"
          action={
            onDismissDelta ? (
              <Button type="button" variant="ghost" size="sm" onClick={onDismissDelta}>
                Dismiss
              </Button>
            ) : undefined
          }
        >
          <p>
            Previous quote total{" "}
            <span className="font-medium">
              {formatMinorCurrency(quoteDelta.previousGrandTotalMinor, "INR")}
            </span>{" "}
            updated to{" "}
            <span className="font-semibold">
              {formatMinorCurrency(quoteDelta.nextGrandTotalMinor, "INR")}
            </span>
            .
          </p>
          {quoteDelta.changedFields.length > 0 ? (
            <ul className="mt-1 list-disc pl-5 text-xs">
              {quoteDelta.changedFields.map((item) => (
                <li key={item}>{item}</li>
              ))}
            </ul>
          ) : null}
        </Alert>
      ) : null}

      {status === "QUOTE_EXPIRED" ? (
        <Alert tone="warning" title="Authoritative checkout quote expired">
          <p>
            Your 10-minute server checkout quote has expired. Refresh your quote to lock current
            shipping, coupon, and GST totals before continuing.
          </p>
          <div className="mt-2">
            <Button
              type="button"
              variant="primary"
              size="sm"
              disabled={!canCalculateQuote || isQuotePending}
              onClick={onRefreshQuote}
              data-slot="checkout-refresh-expired-quote"
            >
              {isQuotePending ? "Refreshing quote…" : "Refresh quote"}
            </Button>
          </div>
        </Alert>
      ) : null}

      {status === "QUOTE_INVALIDATED" && quote ? (
        <Alert tone="info" title="Checkout inputs changed — quote refresh required">
          <p>
            Your delivery address, coupon, payment option, or bag changed since your last quote.
            Calculate a fresh quote to confirm final payable amounts.
          </p>
          <div className="mt-2">
            <Button
              type="button"
              variant="primary"
              size="sm"
              disabled={!canCalculateQuote || isQuotePending}
              onClick={onRefreshQuote}
              data-slot="checkout-recalculate-quote"
            >
              {isQuotePending ? "Calculating quote…" : "Calculate updated quote"}
            </Button>
          </div>
        </Alert>
      ) : null}

      {status === "READY_FOR_ORDER_SUBMISSION" && quote ? (
        <div
          data-slot="checkout-quote-valid-banner"
          className="flex flex-wrap items-center justify-between gap-2 rounded-[6px] border border-border bg-surface-subtle p-3"
        >
          <div className="space-y-0.5">
            <div className="flex flex-wrap items-center gap-2">
              <Badge tone="success">Quote locked</Badge>
              <Text className="text-xs font-medium text-ink">Cart v{quote.cartVersion}</Text>
              {remaining ? (
                <Text variant="muted" className="text-xs">
                  Valid for {remaining}
                </Text>
              ) : null}
            </div>
            <Text variant="muted" className="text-xs">
              Server-verified totals for {quote.paymentMethod} to PIN{" "}
              {quote.deliveryAddress?.postalCode}.
            </Text>
          </div>

          <Button
            type="button"
            variant="ghost"
            size="sm"
            disabled={!canCalculateQuote || isQuotePending}
            onClick={onRefreshQuote}
            data-slot="checkout-manual-refresh-quote"
          >
            {isQuotePending ? "Refreshing…" : "Refresh"}
          </Button>
        </div>
      ) : null}

      {blockingReason &&
      status !== "QUOTE_EXPIRED" &&
      status !== "QUOTE_INVALIDATED" &&
      status !== "READY_FOR_ORDER_SUBMISSION" ? (
        <div className="rounded-[6px] border border-border bg-surface-subtle p-3">
          <Text variant="muted" className="text-xs">
            {blockingReason}
          </Text>
        </div>
      ) : null}
    </div>
  );
}
