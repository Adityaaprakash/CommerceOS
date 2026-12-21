"use client";

import * as React from "react";
import Link from "next/link";
import {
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
import type { BrowserCheckoutClient } from "../../lib/checkout/checkout-client";
import type { AuthenticatedCheckoutAccountState } from "../../lib/checkout/checkout-contract";
import { useCart } from "../cart/CartProvider";
import { CheckoutForm } from "./CheckoutForm";

export interface CheckoutPageViewProps {
  readonly brandName: string;
  readonly initialMediaByItemId?: CartItemMediaMap;
  readonly initialAccountState: AuthenticatedCheckoutAccountState;
  readonly checkoutClientFactory?: () => BrowserCheckoutClient;
}

export function CheckoutPageView({
  brandName,
  initialMediaByItemId = {},
  initialAccountState,
  checkoutClientFactory,
}: CheckoutPageViewProps): React.JSX.Element {
  const { cartStatus, cart, refreshCart } = useCart();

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
              { label: "Checkout" },
            ]}
          />

          <div className="flex flex-wrap items-end justify-between gap-4 border-b border-border pb-4">
            <div className="space-y-1">
              <Text variant="caption" className="text-accent-ink">
                {brandName}
              </Text>
              <Heading as="h1" variant="page">
                Checkout
              </Heading>
              <Text variant="muted" className="text-sm">
                Enter delivery details and review your authoritative GST, shipping, and coupon
                quotation.
              </Text>
            </div>
            <Button asChild variant="outline" size="sm">
              <Link href="/cart" prefetch={false}>
                Edit shopping bag
              </Link>
            </Button>
          </div>

          {cartStatus === "UNAVAILABLE" || !cart ? (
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
          ) : hasUnavailableItems ? (
            <ErrorState
              title="Resolve unavailable items in your bag"
              description="One or more items in your bag exceed current stock or are no longer available. Update or remove them in your shopping bag first."
              action={
                <Button asChild variant="primary" size="md">
                  <Link href="/cart" prefetch={false}>
                    Return to shopping bag
                  </Link>
                </Button>
              }
            />
          ) : (
            <CheckoutForm
              cart={cart}
              mediaByItemId={initialMediaByItemId}
              initialAccountState={initialAccountState}
              checkoutClientFactory={checkoutClientFactory}
            />
          )}
        </Stack>
      </Container>
    </Section>
  );
}
