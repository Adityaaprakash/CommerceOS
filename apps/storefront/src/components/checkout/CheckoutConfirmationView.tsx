"use client";

import * as React from "react";
import Link from "next/link";
import {
  Alert,
  Badge,
  Breadcrumb,
  Button,
  Container,
  Divider,
  EmptyState,
  ErrorState,
  Heading,
  PriceDisplay,
  Section,
  Stack,
  Text,
  formatMinorCurrency,
} from "@commerceos/ui";
import { formatShopperVariantLabel } from "../../lib/cart/cart-media";
import type { BrowserCheckoutClient } from "../../lib/checkout/checkout-client";
import type { OrderPlacementResponse } from "../../lib/checkout/checkout-contract";
import type { SsrOrderConfirmationResult } from "../../lib/checkout/checkout-server";
import type { ConfirmationPaymentStatusParam } from "../../lib/checkout/payment-contract";
import {
  isOrderConfirmedOrPaidStatus,
  isOrderTerminalFailedStatus,
} from "../../lib/checkout/payment-polling";
import { CheckoutPendingPaymentPoller } from "./CheckoutPendingPaymentPoller";
import { CheckoutPrepaidPaymentPanel } from "./CheckoutPrepaidPaymentPanel";
import { useShopperSession } from "../auth/ShopperSessionProvider";

export interface CheckoutConfirmationViewProps {
  readonly brandName: string;
  readonly initialResult: SsrOrderConfirmationResult;
  readonly paymentStatusParam?: ConfirmationPaymentStatusParam;
  readonly cspNonce?: string;
  readonly maxPollDurationMs?: number;
  readonly pollDelayOverrideMs?: number;
  readonly checkoutClientFactory?: () => BrowserCheckoutClient;
}

function readIntMinor(value: number | undefined): number {
  return typeof value === "number" && Number.isSafeInteger(value) ? Math.max(0, value) : 0;
}

function statusBadgeTone(
  status: OrderPlacementResponse["status"],
): "success" | "warning" | "neutral" | "danger" {
  switch (status) {
    case "CONFIRMED":
    case "PROCESSING":
    case "COMPLETED":
      return "success";
    case "PENDING_PAYMENT":
      return "warning";
    case "CANCELLED":
    case "EXPIRED":
    case "RTO_RETURNED":
      return "danger";
    default:
      return "neutral";
  }
}

export function CheckoutConfirmationView({
  brandName,
  initialResult,
  paymentStatusParam = null,
  cspNonce,
  maxPollDurationMs,
  pollDelayOverrideMs,
  checkoutClientFactory,
}: CheckoutConfirmationViewProps): React.JSX.Element {
  const [liveOrder, setLiveOrder] = React.useState<OrderPlacementResponse | null>(
    initialResult.status === "AUTHORIZED" ? initialResult.order : null,
  );
  const [forceRetryMode, setForceRetryMode] = React.useState(false);
  const { session } = useShopperSession();

  const order = liveOrder;

  return (
    <Section spacing="md" data-slot="checkout-confirmation-page">
      <Container>
        <Stack gap="lg">
          <Breadcrumb
            items={[
              { label: "Home", href: "/" },
              { label: "Shopping bag", href: "/cart" },
              { label: "Order confirmation" },
            ]}
          />

          <div className="flex flex-wrap items-end justify-between gap-4 border-b border-border pb-4">
            <div className="space-y-1">
              <Text variant="caption" className="text-accent-ink">
                {brandName}
              </Text>
              <Heading as="h1" variant="page">
                Order confirmation
              </Heading>
              <Text variant="muted" className="text-sm">
                Authoritative order and payment status verified directly with the CommerceOS server.
              </Text>
            </div>
            <div className="flex flex-wrap gap-2">
              {order?.orderId && session.status === "AUTHENTICATED" ? (
                <Button asChild variant="outline" size="sm">
                  <Link href={`/account/orders/${order.orderId}`} prefetch={false}>
                    View in my orders
                  </Link>
                </Button>
              ) : (
                <Button asChild variant="outline" size="sm">
                  <Link href="/track" prefetch={false}>
                    Track order later
                  </Link>
                </Button>
              )}
              <Button asChild variant="outline" size="sm">
                <Link href="/products" prefetch={false}>
                  Continue shopping
                </Link>
              </Button>
            </div>
          </div>

          {initialResult.status === "INVALID_ORDER_ID" ||
          initialResult.status === "UNAUTHORIZED" ||
          initialResult.status === "NOT_FOUND_OR_FORBIDDEN" ? (
            <EmptyState
              title="Order confirmation unavailable"
              description="We could not verify access to an order confirmation from this session. If you placed a guest order on another browser or device, open it from the original session or contact support."
              action={
                <Button asChild variant="primary" size="md">
                  <Link href="/products" prefetch={false}>
                    Browse catalog
                  </Link>
                </Button>
              }
            />
          ) : initialResult.status === "UNAVAILABLE" || !order ? (
            <ErrorState
              title="Unable to load order status right now"
              description="Our order status service is temporarily unreachable. Please reload this page shortly."
              action={
                <Button asChild variant="primary" size="md">
                  <Link href="/cart" prefetch={false}>
                    Return to shopping bag
                  </Link>
                </Button>
              }
            />
          ) : (
            <ConfirmationOrderBody
              order={order}
              brandName={brandName}
              paymentStatusParam={paymentStatusParam}
              cspNonce={cspNonce}
              maxPollDurationMs={maxPollDurationMs}
              pollDelayOverrideMs={pollDelayOverrideMs}
              forceRetryMode={forceRetryMode}
              checkoutClientFactory={checkoutClientFactory}
              onOrderUpdated={setLiveOrder}
              onShowRetryPayment={() => setForceRetryMode(true)}
            />
          )}
        </Stack>
      </Container>
    </Section>
  );
}

interface ConfirmationOrderBodyProps {
  readonly order: OrderPlacementResponse;
  readonly brandName: string;
  readonly paymentStatusParam: ConfirmationPaymentStatusParam;
  readonly cspNonce?: string;
  readonly maxPollDurationMs?: number;
  readonly pollDelayOverrideMs?: number;
  readonly forceRetryMode: boolean;
  readonly checkoutClientFactory?: () => BrowserCheckoutClient;
  readonly onOrderUpdated: (next: OrderPlacementResponse) => void;
  readonly onShowRetryPayment: () => void;
}

function ConfirmationOrderBody({
  order,
  brandName,
  paymentStatusParam,
  cspNonce,
  maxPollDurationMs,
  pollDelayOverrideMs,
  forceRetryMode,
  checkoutClientFactory,
  onOrderUpdated,
  onShowRetryPayment,
}: ConfirmationOrderBodyProps): React.JSX.Element {
  const isCod = order.paymentMethod === "COD";
  const isConfirmed = isOrderConfirmedOrPaidStatus(order.status);
  const isTerminalFailed = isOrderTerminalFailedStatus(order.status);
  const isPrepaidPending = !isCod && order.status === "PENDING_PAYMENT";
  const showPendingPoller =
    isPrepaidPending && paymentStatusParam === "authorized" && !forceRetryMode;

  const grandTotalPaise = readIntMinor(order.grandTotalPaise);
  const subtotalPaise = readIntMinor(order.subtotalPaise);
  const discountPaise = readIntMinor(order.discountPaise);
  const shippingPaise = readIntMinor(order.shippingPaise);
  const codFeePaise = readIntMinor(order.codFeePaise);
  const taxPaise = readIntMinor(order.taxPaise);
  const items = order.items ?? [];

  const headline = isConfirmed
    ? isCod
      ? "Cash on Delivery order confirmed"
      : "Order and payment confirmed"
    : isTerminalFailed
      ? order.status === "EXPIRED"
        ? "Order payment window expired"
        : "Order cancelled or closed"
      : showPendingPoller
        ? "Payment confirmation in progress"
        : "Payment incomplete for this order";

  return (
    <section
      aria-labelledby="confirmation-summary-heading"
      data-slot="confirmation-order-card"
      data-order-id={order.orderId ?? ""}
      data-order-status={order.status ?? ""}
      data-payment-method={order.paymentMethod ?? ""}
      className="space-y-6 rounded-[8px] border border-border bg-surface p-5 sm:p-8"
    >
      <div className="flex flex-wrap items-start justify-between gap-4 border-b border-border pb-4">
        <div className="space-y-1">
          <div className="flex flex-wrap items-center gap-2">
            <Badge tone={statusBadgeTone(order.status)} data-slot="confirmation-status-badge">
              {order.status}
            </Badge>
            <Badge tone="neutral">{order.paymentMethod ?? "PREPAID"}</Badge>
            {isCod && order.codCollectionStatus ? (
              <Badge tone="neutral">COD: {order.codCollectionStatus}</Badge>
            ) : null}
          </div>
          <h2
            id="confirmation-summary-heading"
            className="font-serif text-2xl font-normal text-ink"
          >
            {headline}
          </h2>
          <Text variant="muted" className="text-sm">
            Order reference:{" "}
            <span
              className="font-mono font-semibold text-ink"
              data-slot="confirmation-order-number"
            >
              {order.orderNumber ?? order.orderId}
            </span>
          </Text>
        </div>

        <div className="text-left sm:text-right">
          <Text variant="muted" className="text-xs">
            {isCod ? "Total due on delivery" : isConfirmed ? "Total paid" : "Order total"}
          </Text>
          <PriceDisplay
            amountMinor={grandTotalPaise}
            data-slot="confirmation-grand-total"
            className="text-xl font-semibold text-ink"
          />
        </div>
      </div>

      {isConfirmed && isCod ? (
        <Alert tone="success" title="Cash on Delivery accepted" data-slot="confirmation-cod-banner">
          <p className="text-xs">
            Your order is confirmed and stock is allocated. Payment of{" "}
            {formatMinorCurrency(grandTotalPaise, "INR")} is due upon delivery (collection status:{" "}
            {order.codCollectionStatus ?? "DUE"}).
          </p>
        </Alert>
      ) : null}

      {isConfirmed && !isCod ? (
        <Alert
          tone="success"
          title="Payment captured & verified"
          data-slot="confirmation-paid-banner"
        >
          <p className="text-xs">
            Your online payment of {formatMinorCurrency(grandTotalPaise, "INR")} has been verified
            and confirmed by the server. Thank you for shopping with {brandName}.
          </p>
        </Alert>
      ) : null}

      {isTerminalFailed ? (
        <Alert
          tone="danger"
          title="This order cannot be paid"
          data-slot="confirmation-terminal-banner"
        >
          <p className="text-xs">
            Order <span className="font-mono">{order.orderNumber ?? order.orderId}</span> is in{" "}
            <span className="font-mono">{order.status}</span> status, and its inventory hold is no
            longer active. Add items from the catalog to start a fresh checkout if needed.
          </p>
        </Alert>
      ) : null}

      {showPendingPoller ? (
        <CheckoutPendingPaymentPoller
          order={order}
          maxDurationMs={maxPollDurationMs}
          pollDelayOverrideMs={pollDelayOverrideMs}
          checkoutClientFactory={checkoutClientFactory}
          onOrderUpdated={onOrderUpdated}
          onShowRetryPayment={onShowRetryPayment}
        />
      ) : null}

      {isPrepaidPending && !showPendingPoller ? (
        <CheckoutPrepaidPaymentPanel
          order={order}
          brandName={brandName}
          cspNonce={cspNonce}
          initialFailureBanner={paymentStatusParam === "failed"}
          checkoutClientFactory={checkoutClientFactory}
          onOrderUpdated={onOrderUpdated}
        />
      ) : null}

      {items.length > 0 ? (
        <div className="space-y-2">
          <Text className="text-sm font-semibold text-ink">Order summary items</Text>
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
              <dt className="text-ink-muted">Total GST</dt>
              <dd className="font-medium text-ink">
                <PriceDisplay amountMinor={taxPaise} />
              </dd>
            </div>
          </dl>
          <Divider />
          <div className="flex items-baseline justify-between gap-3">
            <Text className="text-base font-semibold text-ink">
              {isCod ? "Total due on delivery" : isConfirmed ? "Total paid" : "Authoritative total"}
            </Text>
            <PriceDisplay
              amountMinor={grandTotalPaise}
              className="text-lg font-semibold text-ink"
            />
          </div>
        </Stack>
      </div>
    </section>
  );
}
