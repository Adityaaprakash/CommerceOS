"use client";

import * as React from "react";
import Link from "next/link";
import { Alert, Badge, Button, Divider, PriceDisplay, Stack, Text } from "@commerceos/ui";
import { formatShopperVariantLabel } from "../../lib/cart/cart-media";
import type { BrowserCheckoutClient } from "../../lib/checkout/checkout-client";
import type { OrderPlacementResponse } from "../../lib/checkout/checkout-contract";
import { isOrderConfirmedOrPaidStatus } from "../../lib/checkout/payment-polling";
import { CheckoutPrepaidPaymentPanel } from "./CheckoutPrepaidPaymentPanel";

export interface CheckoutOrderResultCardProps {
  readonly order: OrderPlacementResponse;
  readonly brandName?: string;
  readonly cspNonce?: string;
  readonly checkoutClientFactory?: () => BrowserCheckoutClient;
  readonly isRefreshingStatus: boolean;
  readonly statusRefreshError: string | null;
  readonly onRefreshStatus: () => void;
  readonly onOrderUpdated?: (order: OrderPlacementResponse) => void;
}

function readIntMinor(value: number | undefined): number {
  return typeof value === "number" && Number.isSafeInteger(value) ? Math.max(0, value) : 0;
}

function statusBadgeTone(
  status: OrderPlacementResponse["status"],
): "success" | "warning" | "neutral" | "danger" {
  switch (status) {
    case "CONFIRMED":
    case "COMPLETED":
      return "success";
    case "PENDING_PAYMENT":
    case "PROCESSING":
      return "warning";
    case "CANCELLED":
    case "EXPIRED":
    case "RTO_RETURNED":
      return "danger";
    default:
      return "neutral";
  }
}

export function CheckoutOrderResultCard({
  order,
  brandName = "CommerceOS Storefront",
  cspNonce,
  checkoutClientFactory,
  isRefreshingStatus,
  statusRefreshError,
  onRefreshStatus,
  onOrderUpdated,
}: CheckoutOrderResultCardProps): React.JSX.Element {
  const isCod = order.paymentMethod === "COD";
  const isConfirmed = isOrderConfirmedOrPaidStatus(order.status);
  const grandTotalPaise = readIntMinor(order.grandTotalPaise);
  const subtotalPaise = readIntMinor(order.subtotalPaise);
  const discountPaise = readIntMinor(order.discountPaise);
  const shippingPaise = readIntMinor(order.shippingPaise);
  const codFeePaise = readIntMinor(order.codFeePaise);
  const taxPaise = readIntMinor(order.taxPaise);
  const items = order.items ?? [];

  return (
    <section
      aria-labelledby="checkout-order-created-heading"
      data-slot="checkout-order-created"
      data-order-id={order.orderId ?? ""}
      data-order-status={order.status ?? ""}
      data-payment-method={order.paymentMethod ?? ""}
      className="space-y-6 rounded-[8px] border border-border bg-surface p-5 sm:p-8"
    >
      <div className="flex flex-wrap items-start justify-between gap-4 border-b border-border pb-4">
        <div className="space-y-1">
          <div className="flex flex-wrap items-center gap-2">
            <Badge tone={statusBadgeTone(order.status)} data-slot="order-status-badge">
              {order.status ?? "PENDING"}
            </Badge>
            <Badge tone="neutral">{order.paymentMethod ?? "PREPAID"}</Badge>
            {order.idempotentReplay ? <Badge tone="neutral">Idempotent replay</Badge> : null}
          </div>
          <h2
            id="checkout-order-created-heading"
            className="font-serif text-2xl font-normal text-ink"
          >
            {isCod
              ? "Cash on Delivery order confirmed"
              : isConfirmed
                ? "Order and payment confirmed"
                : "Prepaid order created — payment pending"}
          </h2>
          <Text variant="muted" className="text-sm">
            Order reference:{" "}
            <span className="font-mono font-semibold text-ink" data-slot="created-order-number">
              {order.orderNumber ?? order.orderId}
            </span>
          </Text>
        </div>

        <Button
          type="button"
          variant="outline"
          size="sm"
          disabled={isRefreshingStatus || !order.orderId}
          onClick={onRefreshStatus}
          data-slot="refresh-order-status-btn"
        >
          {isRefreshingStatus ? "Refreshing status…" : "Refresh order status"}
        </Button>
      </div>

      {statusRefreshError ? (
        <Alert tone="warning" title="Could not refresh order status">
          <p>{statusRefreshError}</p>
        </Alert>
      ) : null}

      {isCod ? (
        <Alert tone="success" title="Payment due on delivery" data-slot="cod-order-notice">
          <div>
            Your Cash on Delivery order is confirmed with stock allocated. Total payable on
            delivery:{" "}
            <span className="font-semibold">
              <PriceDisplay amountMinor={grandTotalPaise} />
            </span>{" "}
            (collection status: {order.codCollectionStatus ?? "DUE"}). No online payment was
            initiated.
          </div>
        </Alert>
      ) : isConfirmed ? (
        <Alert
          tone="success"
          title="Payment captured & verified"
          data-slot="prepaid-order-confirmed"
        >
          <div>
            Your prepaid payment of{" "}
            <span className="font-semibold">
              <PriceDisplay amountMinor={grandTotalPaise} />
            </span>{" "}
            is verified and confirmed cleanly.
          </div>
        </Alert>
      ) : (
        <CheckoutPrepaidPaymentPanel
          order={order}
          brandName={brandName}
          cspNonce={cspNonce}
          checkoutClientFactory={checkoutClientFactory}
          onOrderUpdated={onOrderUpdated}
        />
      )}

      {items.length > 0 ? (
        <div className="space-y-2">
          <Text className="text-sm font-semibold text-ink">Authoritative order items</Text>
          <ul className="divide-y divide-border rounded-[6px] border border-border bg-surface-subtle px-4">
            {items.map((item, idx) => (
              <li
                key={item.itemId ?? `${item.variantId ?? idx}`}
                className="flex flex-wrap items-start justify-between gap-3 py-3 text-sm"
              >
                <div className="min-w-0 flex-1 space-y-1">
                  <Text className="break-words font-medium text-ink [overflow-wrap:anywhere]">
                    {item.title ?? "Ordered item"}
                  </Text>
                  <Text variant="muted" className="break-words text-xs">
                    {formatShopperVariantLabel(item.optionSignature)
                      ? `${formatShopperVariantLabel(item.optionSignature)} · `
                      : ""}
                    {item.sku ? `SKU ${item.sku} · ` : ""}Qty {item.quantity ?? 1}
                  </Text>
                  {item.addons && item.addons.length > 0 ? (
                    <ul className="space-y-0.5 text-xs text-ink-muted">
                      {item.addons.map((addon, aIdx) => (
                        <li
                          key={addon.addonId ?? `${aIdx}`}
                          className="break-words [overflow-wrap:anywhere]"
                        >
                          {addon.label ?? addon.addonCode}: {addon.inputValue ?? "Selected"}
                        </li>
                      ))}
                    </ul>
                  ) : null}
                </div>
                <PriceDisplay
                  amountMinor={readIntMinor(item.lineTotalPaise)}
                  className="shrink-0 font-medium text-ink"
                />
              </li>
            ))}
          </ul>
        </div>
      ) : null}

      <div className="rounded-[6px] border border-border bg-surface-subtle p-4">
        <Stack gap="xs">
          <dl className="space-y-1.5 text-sm">
            <div className="flex items-center justify-between gap-3">
              <dt className="text-ink-muted">Merchandise subtotal</dt>
              <dd className="font-medium text-ink">
                <PriceDisplay amountMinor={subtotalPaise} />
              </dd>
            </div>
            {discountPaise > 0 ? (
              <div className="flex items-center justify-between gap-3 text-success">
                <dt>Discounts</dt>
                <dd className="font-medium">
                  -<PriceDisplay amountMinor={discountPaise} />
                </dd>
              </div>
            ) : null}
            <div className="flex items-center justify-between gap-3">
              <dt className="text-ink-muted">Shipping</dt>
              <dd className="font-medium text-ink">
                <PriceDisplay amountMinor={shippingPaise} />
              </dd>
            </div>
            {codFeePaise > 0 ? (
              <div className="flex items-center justify-between gap-3">
                <dt className="text-ink-muted">Cash on Delivery fee</dt>
                <dd className="font-medium text-ink">
                  <PriceDisplay amountMinor={codFeePaise} />
                </dd>
              </div>
            ) : null}
            <div className="flex items-center justify-between gap-3">
              <dt className="text-ink-muted">Total GST (snapshot)</dt>
              <dd className="font-medium text-ink">
                <PriceDisplay amountMinor={taxPaise} />
              </dd>
            </div>
          </dl>
          <Divider />
          <div className="flex items-baseline justify-between gap-3">
            <Text className="text-base font-semibold text-ink">
              {isCod ? "Total payable on delivery" : "Authoritative order total"}
            </Text>
            <PriceDisplay
              amountMinor={grandTotalPaise}
              data-slot="order-created-grand-total"
              className="text-lg font-semibold text-ink"
            />
          </div>
        </Stack>
      </div>

      <div className="flex flex-wrap items-center gap-3">
        {order.orderId ? (
          <Button asChild variant={isCod || isConfirmed ? "primary" : "outline"} size="md">
            <Link
              href={`/checkout/confirmation?orderId=${encodeURIComponent(order.orderId)}`}
              prefetch={false}
              data-slot="open-confirmation-page-link"
            >
              View confirmation details
            </Link>
          </Button>
        ) : null}
        <Button asChild variant={order.orderId ? "outline" : "primary"} size="md">
          <Link href="/products" prefetch={false}>
            Continue shopping
          </Link>
        </Button>
        <Button asChild variant="outline" size="md">
          <Link href="/cart" prefetch={false}>
            View shopping bag
          </Link>
        </Button>
      </div>
    </section>
  );
}
