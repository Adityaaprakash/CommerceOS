import Link from "next/link";
import { RotateCcw } from "lucide-react";
import type { ExchangeResponse, ReturnResponse } from "@commerceos/api-client";
import { Badge, Button, EmptyState, Text } from "@commerceos/ui";
import {
  formatExchangeStatusBadge,
  formatReturnReasonLabel,
  formatReturnStatusBadge,
} from "../../lib/after-sales/after-sales-format";
import { formatOrderDate } from "../../lib/orders/orders-format";

export interface ReturnOrderEntry {
  readonly orderId: string;
  readonly orderNumber: string;
  readonly returns: readonly ReturnResponse[];
  readonly exchanges: readonly ExchangeResponse[];
}

export interface ReturnsIndexViewProps {
  readonly entries: readonly ReturnOrderEntry[];
}

export function ReturnsIndexView({ entries }: ReturnsIndexViewProps): React.JSX.Element {
  const flatReturns = entries.flatMap((entry) =>
    entry.returns.map((ret) => ({
      orderId: entry.orderId,
      orderNumber: entry.orderNumber,
      ret,
    })),
  );
  const flatExchanges = entries.flatMap((entry) =>
    entry.exchanges.map((ex) => ({
      orderId: entry.orderId,
      orderNumber: entry.orderNumber,
      ex,
    })),
  );

  if (flatReturns.length === 0 && flatExchanges.length === 0) {
    return (
      <EmptyState
        icon={<RotateCcw className="h-6 w-6" aria-hidden="true" />}
        title="No returns or exchanges"
        description="Eligible post-delivery returns and equal-price exchanges submitted from your orders will appear here."
        action={
          <Button asChild variant="primary">
            <Link href="/account/orders" prefetch={false}>
              View orders
            </Link>
          </Button>
        }
      />
    );
  }

  return (
    <div className="space-y-6" data-slot="account-returns-index">
      {flatReturns.length > 0 ? (
        <ul className="space-y-4">
          {flatReturns.map(({ orderId, orderNumber, ret }) => {
            const badge = formatReturnStatusBadge(ret.status);
            return (
              <li
                key={ret.id}
                data-slot="account-return-card"
                className="rounded-[8px] border border-border bg-surface p-5"
              >
                <div className="flex flex-wrap items-start justify-between gap-3">
                  <div className="space-y-1">
                    <div className="flex flex-wrap items-center gap-2">
                      <p className="font-semibold text-ink">Order {orderNumber}</p>
                      <Badge tone={badge.tone}>{badge.label}</Badge>
                    </div>
                    <Text variant="muted" className="text-xs">
                      {formatReturnReasonLabel(ret.reason)} ·{" "}
                      {ret.requestedResolution === "EXCHANGE" ? "Exchange" : "Refund"} · Requested{" "}
                      {formatOrderDate(ret.createdAt)}
                    </Text>
                  </div>
                  <Button asChild variant="outline" size="sm">
                    <Link href={`/account/returns/${ret.id}?orderId=${orderId}`} prefetch={false}>
                      View return
                    </Link>
                  </Button>
                </div>
              </li>
            );
          })}
        </ul>
      ) : null}

      {flatExchanges.length > 0 ? (
        <div className="space-y-3">
          <Text variant="caption" className="text-ink-muted">
            Exchanges
          </Text>
          <ul className="space-y-3">
            {flatExchanges.map(({ orderId, orderNumber, ex }) => {
              const badge = formatExchangeStatusBadge(ex.status);
              return (
                <li
                  key={ex.id}
                  className="rounded-[8px] border border-border bg-surface p-4 text-sm"
                >
                  <div className="flex flex-wrap items-center justify-between gap-2">
                    <div className="flex flex-wrap items-center gap-2">
                      <span className="font-medium text-ink">Order {orderNumber}</span>
                      <Badge tone={badge.tone}>{badge.label}</Badge>
                    </div>
                    <Button asChild variant="ghost" size="sm">
                      <Link href={`/account/orders/${orderId}`} prefetch={false}>
                        View order
                      </Link>
                    </Button>
                  </div>
                </li>
              );
            })}
          </ul>
        </div>
      ) : null}
    </div>
  );
}
