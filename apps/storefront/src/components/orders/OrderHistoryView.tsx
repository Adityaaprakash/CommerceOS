"use client";

import * as React from "react";
import Link from "next/link";
import { Package } from "lucide-react";
import type { ShopperOrderPageResponse, ShopperOrderSummaryView } from "@commerceos/api-client";
import { Alert, Badge, Button, EmptyState, Text, formatMinorCurrency } from "@commerceos/ui";
import { formatShopperVariantLabel } from "../../lib/cart/cart-media";
import {
  createBrowserOrdersClient,
  type BrowserOrdersClient,
} from "../../lib/orders/orders-client";
import { formatOrderDate, formatOrderStatusBadge, safeMinor } from "../../lib/orders/orders-format";

export interface OrderHistoryViewProps {
  readonly initialPage: ShopperOrderPageResponse;
  readonly clientFactory?: () => BrowserOrdersClient;
}

export function OrderHistoryView({
  initialPage,
  clientFactory,
}: OrderHistoryViewProps): React.JSX.Element {
  const client = React.useMemo(
    () => (clientFactory ? clientFactory() : createBrowserOrdersClient()),
    [clientFactory],
  );
  const [items, setItems] = React.useState<readonly ShopperOrderSummaryView[]>(
    initialPage.items ?? [],
  );
  const [nextCursor, setNextCursor] = React.useState<string | null>(initialPage.nextCursor ?? null);
  const [hasMore, setHasMore] = React.useState<boolean>(Boolean(initialPage.hasMore));
  const [loadingMore, setLoadingMore] = React.useState(false);
  const [errorMsg, setErrorMsg] = React.useState<string | null>(null);

  async function handleLoadMore() {
    if (loadingMore || !nextCursor) {
      return;
    }
    setLoadingMore(true);
    setErrorMsg(null);
    try {
      const page = await client.listOrders(nextCursor, 10);
      setItems((prev) => [...prev, ...(page.items ?? [])]);
      setNextCursor(page.nextCursor ?? null);
      setHasMore(Boolean(page.hasMore && page.nextCursor));
    } catch {
      setErrorMsg("Could not load additional orders right now. Please try again.");
    } finally {
      setLoadingMore(false);
    }
  }

  if (items.length === 0) {
    return (
      <EmptyState
        icon={<Package className="h-6 w-6" aria-hidden="true" />}
        title="No orders yet"
        description="Orders you place with this account will appear here with tracking details and GST invoices."
        action={
          <Button asChild variant="primary">
            <Link href="/products" prefetch={false}>
              Start shopping
            </Link>
          </Button>
        }
      />
    );
  }

  return (
    <div className="space-y-4" data-slot="account-orders-list">
      {errorMsg ? (
        <Alert tone="danger" title="Could not load more orders">
          {errorMsg}
        </Alert>
      ) : null}

      <ul className="space-y-4">
        {items.map((order) => {
          const badge = formatOrderStatusBadge(order.status);
          const previews = order.itemPreviews ?? [];
          return (
            <li
              key={order.orderId}
              data-slot="account-order-card"
              className="rounded-[8px] border border-border bg-surface p-5"
            >
              <div className="flex flex-wrap items-start justify-between gap-3 border-b border-border pb-3">
                <div className="space-y-1">
                  <p className="font-semibold text-ink">{order.orderNumber}</p>
                  <Text variant="muted" className="text-xs">
                    Placed {formatOrderDate(order.createdAt)} ·{" "}
                    {order.paymentMethod === "COD" ? "Cash on Delivery" : "Prepaid"} ·{" "}
                    {order.totalUnits ?? 0} {order.totalUnits === 1 ? "unit" : "units"}
                  </Text>
                </div>
                <div className="flex flex-wrap items-center gap-2">
                  <Badge tone={badge.tone}>{badge.label}</Badge>
                  {order.exceptionFlag ? <Badge tone="danger">Attention needed</Badge> : null}
                  <span className="text-sm font-semibold text-ink tabular-nums">
                    {formatMinorCurrency(safeMinor(order.grandTotalPaise), "INR")}
                  </span>
                </div>
              </div>

              {previews.length > 0 ? (
                <ul className="mt-3 space-y-1.5 text-sm text-ink-muted">
                  {previews.map((item, idx) => (
                    <li
                      key={`${order.orderId}-${item.variantId ?? idx}-${idx}`}
                      className="flex flex-wrap items-baseline justify-between gap-2"
                    >
                      <span className="min-w-0 break-words">
                        <span className="font-medium text-ink">{item.title}</span>
                        {formatShopperVariantLabel(item.optionSignature) ? (
                          <span className="text-xs text-ink-muted">
                            {" "}
                            · {formatShopperVariantLabel(item.optionSignature)}
                          </span>
                        ) : null}
                        <span className="text-xs text-ink-muted"> × {item.quantity}</span>
                      </span>
                      <span className="shrink-0 text-xs tabular-nums">
                        {formatMinorCurrency(safeMinor(item.lineTotalPaise), "INR")}
                      </span>
                    </li>
                  ))}
                </ul>
              ) : null}

              <div className="mt-4 flex flex-wrap justify-end gap-2">
                <Button asChild variant="outline" size="sm">
                  <Link href={`/account/orders/${order.orderId}`} prefetch={false}>
                    View order details
                  </Link>
                </Button>
              </div>
            </li>
          );
        })}
      </ul>

      {hasMore && nextCursor ? (
        <div className="flex justify-center pt-2">
          <Button
            type="button"
            variant="outline"
            loading={loadingMore}
            loadingText="Loading"
            onClick={handleLoadMore}
            data-slot="account-orders-load-more"
          >
            Load more orders
          </Button>
        </div>
      ) : null}
    </div>
  );
}
