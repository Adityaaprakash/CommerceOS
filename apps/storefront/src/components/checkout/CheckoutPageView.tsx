"use client";

import * as React from "react";
import Link from "next/link";
import {
  Alert,
  Breadcrumb,
  Button,
  Container,
  EmptyState,
  ErrorState,
  Heading,
  Section,
  Stack,
  Text,
} from "@commerceos/ui";
import type { CartItemMediaMap } from "../../lib/cart/cart-media";
import {
  createBrowserCheckoutClient,
  type BrowserCheckoutClient,
} from "../../lib/checkout/checkout-client";
import type {
  AuthenticatedCheckoutAccountState,
  OrderPlacementResponse,
} from "../../lib/checkout/checkout-contract";
import { classifyOrderPlacementError } from "../../lib/checkout/checkout-errors";
import { CartMergeBanner } from "../cart/CartMergeBanner";
import { useCart } from "../cart/CartProvider";
import { CheckoutForm } from "./CheckoutForm";
import { CheckoutOrderResultCard } from "./CheckoutOrderResultCard";

export interface CheckoutPageViewProps {
  readonly brandName: string;
  readonly initialMediaByItemId?: CartItemMediaMap;
  readonly initialAccountState: AuthenticatedCheckoutAccountState;
  readonly cspNonce?: string;
  readonly checkoutClientFactory?: () => BrowserCheckoutClient;
}

export function CheckoutPageView({
  brandName,
  initialMediaByItemId = {},
  initialAccountState,
  cspNonce,
  checkoutClientFactory,
}: CheckoutPageViewProps): React.JSX.Element {
  const {
    cartStatus,
    cart,
    mutatingAction,
    mergeState,
    dismissMergeState,
    refreshCart,
    retryGuestCartMerge,
  } = useCart();
  const [createdOrder, setCreatedOrder] = React.useState<OrderPlacementResponse | null>(null);
  const [isRefreshingOrderStatus, setIsRefreshingOrderStatus] = React.useState(false);
  const [orderStatusError, setOrderStatusError] = React.useState<string | null>(null);

  const checkoutClient = React.useMemo(
    () => (checkoutClientFactory ? checkoutClientFactory() : createBrowserCheckoutClient()),
    [checkoutClientFactory],
  );

  const handleRefreshCreatedOrderStatus = React.useCallback(async () => {
    const orderId = createdOrder?.orderId;
    if (!orderId || isRefreshingOrderStatus) {
      return;
    }
    setIsRefreshingOrderStatus(true);
    setOrderStatusError(null);
    try {
      const updated = await checkoutClient.getOrderStatus(orderId);
      setCreatedOrder(updated);
    } catch (err) {
      const classified = classifyOrderPlacementError(err);
      setOrderStatusError(classified.message);
    } finally {
      setIsRefreshingOrderStatus(false);
    }
  }, [createdOrder?.orderId, isRefreshingOrderStatus, checkoutClient]);

  const items = React.useMemo(() => cart?.items ?? [], [cart?.items]);
  const hasUnavailableItems = items.some((item) => !item.available);

  return (
    <Section spacing="md" data-slot="checkout-page">
      <Container>
        <Stack gap="lg">
          <Breadcrumb
            items={[
              { label: "Home", href: "/" },
              { label: "Shopping bag", href: "/cart" },
              { label: createdOrder ? "Order summary" : "Checkout" },
            ]}
          />

          <div className="flex flex-wrap items-end justify-between gap-4 border-b border-border pb-4">
            <div className="space-y-1">
              <Text variant="caption" className="text-accent-ink">
                {brandName}
              </Text>
              <Heading as="h1" variant="page">
                {createdOrder
                  ? createdOrder.paymentMethod === "COD"
                    ? "Order placed"
                    : "Order created"
                  : "Checkout"}
              </Heading>
              <Text variant="muted" className="text-sm">
                {createdOrder
                  ? createdOrder.paymentMethod === "COD"
                    ? "Your Cash on Delivery order is confirmed with authoritative stock allocation."
                    : createdOrder.status === "CONFIRMED"
                      ? "Your prepaid payment is verified and confirmed."
                      : "Complete your Razorpay payment below while your inventory hold remains active."
                  : "Enter delivery details and review your authoritative GST, shipping, and coupon quotation."}
              </Text>
            </div>
            {!createdOrder ? (
              <Button asChild variant="outline" size="sm">
                <Link href="/cart" prefetch={false}>
                  Edit shopping bag
                </Link>
              </Button>
            ) : null}
          </div>

          {createdOrder ? (
            <CheckoutOrderResultCard
              order={createdOrder}
              brandName={brandName}
              cspNonce={cspNonce}
              checkoutClientFactory={checkoutClientFactory}
              isRefreshingStatus={isRefreshingOrderStatus}
              statusRefreshError={orderStatusError}
              onRefreshStatus={() => {
                void handleRefreshCreatedOrderStatus();
              }}
              onOrderUpdated={setCreatedOrder}
            />
          ) : cartStatus === "UNAVAILABLE" || !cart ? (
            <ErrorState
              title="Checkout bag service unavailable"
              description="We could not verify your shopping bag right now. Please try refreshing."
              action={
                <Button
                  type="button"
                  variant="primary"
                  size="sm"
                  onClick={() => {
                    void refreshCart();
                  }}
                >
                  Retry bag lookup
                </Button>
              }
            />
          ) : cartStatus === "EXPIRED" ? (
            <EmptyState
              title="Your shopping bag session expired"
              description="Return to the storefront catalog or shopping bag to add items before checking out."
              action={
                <Button asChild variant="primary" size="md">
                  <Link href="/products" prefetch={false}>
                    Browse catalog
                  </Link>
                </Button>
              }
            />
          ) : items.length === 0 ? (
            <EmptyState
              title="Your shopping bag is empty"
              description="Add a product to your bag before preparing a checkout quote."
              action={
                <Button asChild variant="primary" size="md">
                  <Link href="/products" prefetch={false}>
                    Browse catalog
                  </Link>
                </Button>
              }
            />
          ) : (
            <>
              <CartMergeBanner
                mergeState={mergeState}
                isRetrying={mutatingAction?.type === "MERGE"}
                showReviewLink={mergeState.status === "MERGED_WITH_WARNINGS"}
                onRetry={() => {
                  void retryGuestCartMerge();
                }}
                onDismiss={dismissMergeState}
              />

              {hasUnavailableItems ? (
                <Alert
                  tone="danger"
                  title="Resolve unavailable items in your bag"
                  data-slot="checkout-unavailable-alert"
                >
                  <p className="text-xs">
                    One or more items in your bag exceed current stock or are no longer available.
                    Your entered checkout details are preserved while you update your bag or retry.
                  </p>
                  <div className="mt-2.5 flex flex-wrap gap-2">
                    <Button asChild variant="primary" size="sm">
                      <Link href="/cart" prefetch={false}>
                        Return to shopping bag
                      </Link>
                    </Button>
                    <Button
                      type="button"
                      variant="outline"
                      size="sm"
                      onClick={() => {
                        void refreshCart();
                      }}
                    >
                      Refresh bag state
                    </Button>
                  </div>
                </Alert>
              ) : null}

              <CheckoutForm
                cart={cart}
                mediaByItemId={initialMediaByItemId}
                initialAccountState={initialAccountState}
                brandName={brandName}
                cspNonce={cspNonce}
                checkoutClientFactory={checkoutClientFactory}
                onOrderCreated={(order) => {
                  setCreatedOrder(order);
                }}
              />
            </>
          )}
        </Stack>
      </Container>
    </Section>
  );
}
