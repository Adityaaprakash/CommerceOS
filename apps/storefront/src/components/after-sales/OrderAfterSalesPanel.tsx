"use client";

import * as React from "react";
import Link from "next/link";
import { useRouter } from "next/navigation";
import { RotateCcw } from "lucide-react";
import type {
  CancellationResponse,
  ExchangeResponse,
  ReturnResponse,
  ShopperOrderDetailResponse,
} from "@commerceos/api-client";
import { Alert, Badge, Button, Dialog, Field, Heading, Text, Textarea } from "@commerceos/ui";
import {
  createBrowserAfterSalesClient,
  type BrowserAfterSalesClient,
} from "../../lib/after-sales/after-sales-client";
import {
  formatCancellationStatusBadge,
  formatExchangeStatusBadge,
  formatReturnReasonLabel,
  formatReturnStatusBadge,
} from "../../lib/after-sales/after-sales-format";
import { StorefrontApiError } from "../../lib/api/errors";
import { requireCsrfToken } from "../../lib/auth/auth-validation";
import { formatOrderTimestamp } from "../../lib/orders/orders-format";

export interface OrderAfterSalesPanelProps {
  readonly order: ShopperOrderDetailResponse;
  readonly initialCancellations: readonly CancellationResponse[];
  readonly initialReturns: readonly ReturnResponse[];
  readonly initialExchanges: readonly ExchangeResponse[];
  readonly clientFactory?: () => BrowserAfterSalesClient;
}

function makeIdempotencyKey(prefix: string): string {
  const rand =
    typeof crypto !== "undefined" && typeof crypto.randomUUID === "function"
      ? crypto.randomUUID()
      : `${Date.now()}-${Math.random().toString(36).slice(2, 10)}`;
  return `${prefix}-${rand}`;
}

export function OrderAfterSalesPanel({
  order,
  initialCancellations,
  initialReturns,
  initialExchanges,
  clientFactory,
}: OrderAfterSalesPanelProps): React.JSX.Element {
  const router = useRouter();
  const client = React.useMemo(
    () => (clientFactory ? clientFactory() : createBrowserAfterSalesClient()),
    [clientFactory],
  );
  const [cancellations, setCancellations] =
    React.useState<readonly CancellationResponse[]>(initialCancellations);
  const [cancelOpen, setCancelOpen] = React.useState(false);
  const [reason, setReason] = React.useState("");
  const [busy, setBusy] = React.useState(false);
  const [feedback, setFeedback] = React.useState<{
    readonly tone: "success" | "warning" | "danger" | "info";
    readonly title: string;
    readonly message: string;
  } | null>(null);
  const cancelKeyRef = React.useRef<string | null>(null);

  const items = order.items ?? [];
  const hasUnshippedItems = items.some(
    (item) => (item.orderedQty ?? 0) - (item.cancelledQty ?? 0) - (item.shippedQty ?? 0) > 0,
  );
  const hasDeliveredItems = items.some((item) => (item.deliveredQty ?? 0) > 0);
  const canRequestCancel =
    (order.status === "PENDING_PAYMENT" ||
      order.status === "CONFIRMED" ||
      order.status === "PROCESSING") &&
    hasUnshippedItems;
  const canRequestReturn = hasDeliveredItems || order.status === "COMPLETED";

  async function handleConfirmCancel() {
    if (!order.orderId || busy) {
      return;
    }
    const cleanReason = reason.trim();
    if (cleanReason.length === 0 || cleanReason.length > 300) {
      setFeedback({
        tone: "danger",
        title: "Cancellation reason required",
        message: "Please enter a brief cancellation reason (1 to 300 characters).",
      });
      return;
    }
    setBusy(true);
    setFeedback(null);
    if (!cancelKeyRef.current) {
      cancelKeyRef.current = makeIdempotencyKey("cos-cancel");
    }
    try {
      const csrf = await client.getCsrfToken();
      const created = await client.requestCancellation(
        order.orderId,
        { reason: cleanReason },
        cancelKeyRef.current,
        requireCsrfToken(csrf.csrfToken),
      );
      cancelKeyRef.current = null;
      setCancelOpen(false);
      setReason("");
      setCancellations((prev) => [created, ...prev.filter((c) => c.id !== created.id)]);
      setFeedback({
        tone:
          created.status === "PENDING_REVIEW"
            ? "info"
            : created.status === "RECOVERY_REQUIRED"
              ? "warning"
              : "success",
        title:
          created.status === "PENDING_REVIEW"
            ? "Cancellation submitted for review"
            : created.status === "RECOVERY_REQUIRED"
              ? "Cancellation applied — refund recovery queued"
              : "Cancellation processed",
        message:
          created.status === "PENDING_REVIEW"
            ? "Because fulfilment has already started, the merchant will review this request before releasing inventory."
            : created.financialRecoveryPending
              ? "Your order cancellation has been applied and refund recovery is queued with the server."
              : "Your eligible unshipped items have been cancelled.",
      });
      router.refresh();
    } catch (error) {
      const detail =
        error instanceof StorefrontApiError
          ? error.detail
          : "Could not submit your cancellation request right now. Please try again.";
      setFeedback({
        tone: "danger",
        title: "Cancellation request not applied",
        message: detail,
      });
    } finally {
      setBusy(false);
    }
  }

  return (
    <section
      aria-labelledby="order-after-sales-heading"
      data-slot="order-after-sales-panel"
      className="space-y-4 rounded-[8px] border border-border bg-surface p-5 sm:p-6"
    >
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-border pb-3">
        <div className="space-y-0.5">
          <Heading as="h2" variant="section" id="order-after-sales-heading">
            Cancellations, returns &amp; exchanges
          </Heading>
          <Text variant="muted" className="text-xs">
            Request pre-dispatch cancellation, initiate eligible post-delivery returns, or track
            exchanges.
          </Text>
        </div>
        <div className="flex flex-wrap gap-2">
          {canRequestCancel ? (
            <Button
              type="button"
              variant="outline"
              size="sm"
              onClick={() => {
                setFeedback(null);
                setCancelOpen(true);
              }}
              data-slot="open-cancel-order-btn"
            >
              Request cancellation
            </Button>
          ) : null}
          {canRequestReturn && order.orderId ? (
            <Button asChild variant="outline" size="sm" data-slot="start-return-link">
              <Link href={`/account/returns/new?orderId=${order.orderId}`} prefetch={false}>
                <RotateCcw className="h-3.5 w-3.5" aria-hidden="true" />
                <span>Request return</span>
              </Link>
            </Button>
          ) : null}
        </div>
      </div>

      {feedback ? (
        <Alert tone={feedback.tone} title={feedback.title} data-slot="after-sales-feedback">
          {feedback.message}
        </Alert>
      ) : null}

      {cancellations.length === 0 &&
      initialReturns.length === 0 &&
      initialExchanges.length === 0 ? (
        <Text variant="muted" className="text-xs">
          No cancellation, return, or exchange requests have been submitted for this order.
        </Text>
      ) : null}

      {cancellations.length > 0 ? (
        <div className="space-y-2" data-slot="order-cancellations-list">
          <Text variant="caption" className="text-ink-muted">
            Cancellation requests
          </Text>
          <ul className="space-y-2">
            {cancellations.map((c) => {
              const badge = formatCancellationStatusBadge(c.status);
              return (
                <li
                  key={c.id}
                  data-slot="order-cancellation-item"
                  className="rounded-[6px] border border-border bg-surface-subtle p-3 text-xs"
                >
                  <div className="flex flex-wrap items-center justify-between gap-2">
                    <Badge tone={badge.tone}>{badge.label}</Badge>
                    <span className="text-ink-muted">{formatOrderTimestamp(c.createdAt)}</span>
                  </div>
                  {c.financialRecoveryPending ? (
                    <p className="mt-1.5 text-warning">
                      Refund recovery is pending server reconciliation.
                    </p>
                  ) : null}
                </li>
              );
            })}
          </ul>
        </div>
      ) : null}

      {initialReturns.length > 0 ? (
        <div className="space-y-2" data-slot="order-returns-list">
          <Text variant="caption" className="text-ink-muted">
            Return requests
          </Text>
          <ul className="space-y-2">
            {initialReturns.map((ret) => {
              const badge = formatReturnStatusBadge(ret.status);
              return (
                <li
                  key={ret.id}
                  className="flex flex-wrap items-center justify-between gap-3 rounded-[6px] border border-border bg-surface-subtle p-3 text-xs"
                >
                  <div className="space-y-1">
                    <div className="flex flex-wrap items-center gap-2">
                      <Badge tone={badge.tone}>{badge.label}</Badge>
                      <span className="font-medium text-ink">
                        {formatReturnReasonLabel(ret.reason)}
                      </span>
                      <span className="text-ink-muted">
                        · {ret.requestedResolution === "EXCHANGE" ? "Exchange" : "Refund"}
                      </span>
                    </div>
                    <p className="text-ink-muted">
                      Submitted {formatOrderTimestamp(ret.createdAt)}
                    </p>
                  </div>
                  <Button asChild variant="outline" size="sm">
                    <Link
                      href={`/account/returns/${ret.id}?orderId=${order.orderId}`}
                      prefetch={false}
                    >
                      View return
                    </Link>
                  </Button>
                </li>
              );
            })}
          </ul>
        </div>
      ) : null}

      {initialExchanges.length > 0 ? (
        <div className="space-y-2" data-slot="order-exchanges-list">
          <Text variant="caption" className="text-ink-muted">
            Exchanges &amp; replacement orders
          </Text>
          <ul className="space-y-2">
            {initialExchanges.map((ex) => {
              const badge = formatExchangeStatusBadge(ex.status);
              return (
                <li
                  key={ex.id}
                  className="rounded-[6px] border border-border bg-surface-subtle p-3 text-xs"
                >
                  <div className="flex flex-wrap items-center justify-between gap-2">
                    <Badge tone={badge.tone}>{badge.label}</Badge>
                    <span className="text-ink-muted">Qty {ex.quantity}</span>
                  </div>
                  {ex.replacementOrderDisplayNumber && ex.replacementOrderId ? (
                    <p className="mt-1.5 text-ink">
                      Replacement order:{" "}
                      <Link
                        href={`/account/orders/${ex.replacementOrderId}`}
                        prefetch={false}
                        className="font-medium underline underline-offset-2"
                      >
                        {ex.replacementOrderDisplayNumber}
                      </Link>
                    </p>
                  ) : null}
                  {ex.refundFallbackPending ? (
                    <p className="mt-1 text-warning">
                      Replacement stock unavailable — refund fallback pending.
                    </p>
                  ) : null}
                </li>
              );
            })}
          </ul>
        </div>
      ) : null}

      <Dialog
        open={cancelOpen}
        onClose={() => {
          if (!busy) {
            setCancelOpen(false);
          }
        }}
        title="Request order cancellation?"
        description="Orders not yet packed may cancel immediately. Orders already in fulfilment are queued for merchant review. Refunds for captured payments are reconciled server-side."
      >
        <div className="space-y-4">
          {feedback && feedback.tone === "danger" ? (
            <Alert tone="danger" title={feedback.title}>
              {feedback.message}
            </Alert>
          ) : null}
          <Field
            label="Reason for cancellation"
            required
            description="Max 300 characters."
            disabled={busy}
          >
            <Textarea
              name="reason"
              rows={3}
              maxLength={300}
              value={reason}
              disabled={busy}
              onChange={(e) => {
                setReason(e.target.value);
                cancelKeyRef.current = null;
              }}
              placeholder="e.g. Ordered the wrong size"
            />
          </Field>
          <div className="flex flex-wrap justify-end gap-2">
            <Button
              type="button"
              variant="outline"
              disabled={busy}
              onClick={() => setCancelOpen(false)}
            >
              Keep order
            </Button>
            <Button
              type="button"
              variant="destructive"
              loading={busy}
              loadingText="Submitting"
              onClick={handleConfirmCancel}
              data-slot="confirm-cancel-order-btn"
            >
              Confirm cancellation
            </Button>
          </div>
        </div>
      </Dialog>
    </section>
  );
}
