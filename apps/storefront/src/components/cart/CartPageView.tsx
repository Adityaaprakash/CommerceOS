"use client";

import * as React from "react";
import type { PublicProductDetail } from "@commerceos/api-client";
import {
  Breadcrumb,
  Button,
  Container,
  Dialog,
  Heading,
  Section,
  Stack,
  Text,
} from "@commerceos/ui";
import { fetchCartItemMediaMapClient, type CartItemMediaMap } from "../../lib/cart/cart-media";
import { CartCheckoutAction } from "./CartCheckoutAction";
import { CartIssueBanner } from "./CartIssueBanner";
import { CartItemCard } from "./CartItemCard";
import { CartMergeBanner } from "./CartMergeBanner";
import { CartPriceSummary } from "./CartPriceSummary";
import { useCart } from "./CartProvider";
import { EmptyCartState } from "./EmptyCartState";

export interface CartPageViewProps {
  readonly brandName: string;
  readonly initialMediaByItemId?: CartItemMediaMap;
}

export function CartPageView({
  brandName,
  initialMediaByItemId = {},
}: CartPageViewProps): React.JSX.Element {
  const {
    cartStatus,
    cart,
    totalUnits,
    isMutating,
    mutatingAction,
    lastError,
    mergeState,
    clearError,
    dismissMergeState,
    refreshCart,
    retryGuestCartMerge,
    updateItemQuantity,
    removeItem,
    clearCart,
  } = useCart();

  const mediaCacheRef = React.useRef<Map<string, PublicProductDetail | null>>(new Map());
  const [clientMedia, setClientMedia] = React.useState<CartItemMediaMap>(initialMediaByItemId);
  const [clearDialogOpen, setClearDialogOpen] = React.useState(false);

  const items = React.useMemo(() => cart?.items ?? [], [cart?.items]);
  const hasUnavailableItems = items.some((item) => !item.available);

  React.useEffect(() => {
    if (items.length === 0) {
      return;
    }
    const missingItems = items.filter((item) => !initialMediaByItemId[item.itemId]);
    if (missingItems.length === 0) {
      return;
    }
    let cancelled = false;
    void fetchCartItemMediaMapClient(missingItems, mediaCacheRef.current).then((resolved) => {
      if (!cancelled) {
        setClientMedia((prev) => ({ ...initialMediaByItemId, ...prev, ...resolved }));
      }
    });
    return () => {
      cancelled = true;
    };
  }, [items, initialMediaByItemId]);

  const effectiveMedia: CartItemMediaMap = { ...initialMediaByItemId, ...clientMedia };
  const count = typeof totalUnits === "number" ? totalUnits : 0;
  const disabledReason = hasUnavailableItems ? "Resolve unavailable items to checkout" : null;

  return (
    <Section spacing="md" data-slot="cart-page">
      <Container>
        <Stack gap="lg">
          <Breadcrumb items={[{ label: "Home", href: "/" }, { label: "Shopping bag" }]} />

          <div className="flex flex-wrap items-end justify-between gap-4 border-b border-border pb-4">
            <div className="space-y-1">
              <Text variant="caption" className="text-accent-ink">
                {brandName}
              </Text>
              <Heading as="h1" variant="page">
                Shopping bag
              </Heading>
              <Text variant="muted" className="text-sm">
                {cartStatus === "UNAVAILABLE"
                  ? "Unable to reach shopping bag service."
                  : count > 0
                    ? `${count} ${count === 1 ? "item" : "items"} ready for review`
                    : "Your bag is currently empty"}
              </Text>
            </div>

            {items.length > 0 ? (
              <Button
                type="button"
                variant="ghost"
                size="sm"
                disabled={isMutating}
                onClick={() => setClearDialogOpen(true)}
                data-slot="cart-clear-trigger"
                className="min-h-11 text-ink-muted hover:text-danger"
              >
                Clear bag
              </Button>
            ) : null}
          </div>

          <CartMergeBanner
            mergeState={mergeState}
            isRetrying={mutatingAction?.type === "MERGE"}
            onRetry={() => {
              void retryGuestCartMerge();
            }}
            onDismiss={dismissMergeState}
          />

          <CartIssueBanner
            cartStatus={cartStatus}
            lastError={lastError}
            warnings={cart?.warnings ?? []}
            hasUnavailableItems={hasUnavailableItems}
            onRefresh={() => {
              void refreshCart();
            }}
            onDismissError={clearError}
          />

          {cartStatus === "UNAVAILABLE" ? null : items.length === 0 ? (
            <EmptyCartState />
          ) : (
            <div className="grid grid-cols-1 items-start gap-8 lg:grid-cols-12">
              <div className="min-w-0 space-y-4 lg:col-span-8" data-slot="cart-page-items">
                {items.map((item) => (
                  <CartItemCard
                    key={item.itemId}
                    item={item}
                    media={effectiveMedia[item.itemId] ?? null}
                    mutatingItemId={mutatingAction?.itemId ?? null}
                    globalBusy={isMutating}
                    onUpdateQuantity={(id, nextQty) => {
                      void updateItemQuantity(id, nextQty);
                    }}
                    onRemoveItem={(id) => {
                      void removeItem(id);
                    }}
                  />
                ))}
              </div>

              <aside
                aria-label="Bag summary"
                data-slot="cart-page-summary"
                className="min-w-0 rounded-[8px] border border-border bg-surface p-5 lg:sticky lg:top-20 lg:col-span-4"
              >
                <Stack gap="md">
                  <Heading as="h2" variant="card">
                    Order summary
                  </Heading>
                  {cart ? <CartPriceSummary cart={cart} /> : null}
                  <CartCheckoutAction
                    disabledReason={disabledReason}
                    isMutating={isMutating}
                    showContinueShoppingLink
                  />
                </Stack>
              </aside>
            </div>
          )}
        </Stack>
      </Container>

      <Dialog
        open={clearDialogOpen}
        onClose={() => setClearDialogOpen(false)}
        title="Clear shopping bag?"
        description="This removes all items from your current bag. You can always add them again from the catalog."
        closeLabel="Cancel clear bag"
        footer={
          <>
            <Button
              type="button"
              variant="outline"
              size="md"
              onClick={() => setClearDialogOpen(false)}
            >
              Keep items
            </Button>
            <Button
              type="button"
              variant="primary"
              size="md"
              loading={isMutating && mutatingAction?.type === "CLEAR"}
              loadingText="Clearing…"
              onClick={() => {
                void clearCart().then((res) => {
                  if (res.ok) {
                    setClearDialogOpen(false);
                  }
                });
              }}
            >
              Clear bag
            </Button>
          </>
        }
      >
        <p className="text-sm text-ink-muted">
          Removing all {count} {count === 1 ? "item" : "items"} will also clear any pending coupon
          selection on this bag.
        </p>
      </Dialog>
    </Section>
  );
}
