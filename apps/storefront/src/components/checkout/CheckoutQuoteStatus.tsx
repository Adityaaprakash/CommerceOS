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
  readonly quoteChangeAckRequired?: boolean;
  readonly blockingReason: string | null;
  readonly isQuotePending: boolean;
  readonly canCalculateQuote: boolean;
  readonly nowMs: number;
  readonly onRefreshQuote: () => void;
  readonly onAcknowledgeDelta?: () => void;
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

function formatDeltaBadgeText(
  deltaMinor: number,
  kind: "subtotal" | "discount" | "charge" | "total",
): string {
  if (deltaMinor === 0) {
    return "Unchanged";
  }
  const abs = formatMinorCurrency(Math.abs(deltaMinor), "INR");
  if (kind === "discount") {
    return deltaMinor > 0 ? `More discount +${abs}` : `Lower discount -${abs}`;
  }
  return deltaMinor > 0 ? `Increase +${abs}` : `Decrease -${abs}`;
}

export function CheckoutQuoteStatus({
  status,
  quote,
  quoteDelta,
  quoteChangeAckRequired = false,
  blockingReason,
  isQuotePending,
  canCalculateQuote,
  nowMs,
  onRefreshQuote,
  onAcknowledgeDelta,
  onDismissDelta,
}: CheckoutQuoteStatusProps): React.JSX.Element {
  const remaining =
    status === "READY_FOR_ORDER_SUBMISSION" ? formatRemainingWindow(quote?.expiresAt, nowMs) : null;

  return (
    <div className="space-y-3" data-slot="checkout-quote-status">
      {quoteDelta ? (
        <Alert
          tone="warning"
          title={
            quoteChangeAckRequired
              ? "Quote changed — review and accept updated totals"
              : "Quote totals updated"
          }
          data-slot="checkout-quote-delta-alert"
          action={
            !quoteChangeAckRequired && onDismissDelta ? (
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
          {quoteDelta.rows.length > 0 ? (
            <div className="mt-2 rounded-[6px] border border-border bg-surface p-2.5 text-xs">
              <dl className="space-y-1.5" data-slot="quote-delta-comparison-table">
                {quoteDelta.rows.map((row) => (
                  <div
                    key={row.key}
                    data-slot={`quote-delta-row-${row.key}`}
                    className={`flex flex-wrap items-center justify-between gap-2 ${
                      row.kind === "total" ? "border-t border-border pt-1.5 font-semibold" : ""
                    }`}
                  >
                    <dt className="text-ink">{row.label}</dt>
                    <dd className="flex flex-wrap items-center gap-2 text-right font-mono">
                      <span className="text-ink-muted line-through">
                        {formatMinorCurrency(row.previousMinor, "INR")}
                      </span>
                      <span aria-hidden="true">-&gt;</span>
                      <span className="font-semibold text-ink">
                        {formatMinorCurrency(row.nextMinor, "INR")}
                      </span>
                      <span
                        className={
                          row.deltaMinor > 0
                            ? "text-warning"
                            : row.deltaMinor < 0
                              ? "text-success"
                              : "text-ink-muted"
                        }
                      >
                        ({formatDeltaBadgeText(row.deltaMinor, row.kind)})
                      </span>
                    </dd>
                  </div>
                ))}
              </dl>
            </div>
          ) : null}
          {quoteDelta.changedFields.length > 0 ? (
            <ul className="mt-1.5 list-disc pl-5 text-xs">
              {quoteDelta.changedFields.map((item) => (
                <li key={item}>{item}</li>
              ))}
            </ul>
          ) : null}
          {quoteChangeAckRequired && onAcknowledgeDelta ? (
            <div className="mt-3 flex flex-wrap items-center gap-2">
              <Button
                type="button"
                variant="primary"
                size="sm"
                onClick={onAcknowledgeDelta}
                data-slot="checkout-acknowledge-quote-delta"
              >
                Accept updated quote ({formatMinorCurrency(quoteDelta.nextGrandTotalMinor, "INR")})
              </Button>
            </div>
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
