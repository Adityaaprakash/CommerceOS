"use client";

import * as React from "react";
import type { PublicProductDetail } from "@commerceos/api-client";
import { Drawer } from "@commerceos/ui";
import { fetchCartItemMediaMapClient, type CartItemMediaMap } from "../../lib/cart/cart-media";
import { CartCheckoutAction } from "./CartCheckoutAction";
import { CartIssueBanner } from "./CartIssueBanner";
import { CartItemCard } from "./CartItemCard";
import { CartMergeBanner } from "./CartMergeBanner";
import { CartPriceSummary } from "./CartPriceSummary";
import { useCart } from "./CartProvider";
import { EmptyCartState } from "./EmptyCartState";

export function CartDrawer(): React.JSX.Element {
  const {
    cartStatus,
    cart,
    totalUnits,
    isMutating,
    mutatingAction,
    lastError,
    mergeState,
    drawerOpen,
    closeDrawer,
    clearError,
    dismissMergeState,
    refreshCart,
    retryGuestCartMerge,
    updateItemQuantity,
    removeItem,
  } = useCart();

  const mediaCacheRef = React.useRef<Map<string, PublicProductDetail | null>>(new Map());
  const [mediaByItemId, setMediaByItemId] = React.useState<CartItemMediaMap>({});

  const items = React.useMemo(() => cart?.items ?? [], [cart?.items]);
  const hasUnavailableItems = items.some((item) => !item.available);

  React.useEffect(() => {
    if (!drawerOpen || items.length === 0) {
      return;
    }
    let cancelled = false;
    void fetchCartItemMediaMapClient(items, mediaCacheRef.current).then((resolved) => {
      if (!cancelled) {
        setMediaByItemId(resolved);
      }
    });
    return () => {
      cancelled = true;
    };
  }, [drawerOpen, items]);

  const count = typeof totalUnits === "number" ? totalUnits : 0;
  const description =
    cartStatus === "UNAVAILABLE"
      ? "Bag status temporarily unavailable"
      : count > 0
        ? `${count} ${count === 1 ? "item" : "items"} in your bag`
        : "Your bag is currently empty";

  const disabledReason =
    cartStatus === "UNAVAILABLE"
      ? "Bag unavailable"
      : hasUnavailableItems
        ? "Resolve unavailable items first"
        : null;

  return (
    <Drawer
      open={drawerOpen}
      onClose={closeDrawer}
      side="right"
      title="Shopping bag"
      description={description}
      closeLabel="Close shopping bag"
      className="max-w-md"
      footer={
        cart && items.length > 0 ? (
          <div className="w-full space-y-4">
            <CartPriceSummary cart={cart} compact />
            <CartCheckoutAction
              disabledReason={disabledReason}
              isMutating={isMutating}
              showViewBagLink
              onNavigate={closeDrawer}
            />
          </div>
        ) : undefined
      }
    >
      <div className="space-y-4" data-slot="cart-drawer-body">
        <CartMergeBanner
          mergeState={mergeState}
          isRetrying={mutatingAction?.type === "MERGE"}
          showReviewLink={mergeState.status === "MERGED_WITH_WARNINGS"}
          onRetry={() => {
            void retryGuestCartMerge();
          }}
          onDismiss={dismissMergeState}
          onNavigate={closeDrawer}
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
          <EmptyCartState compact onContinueShopping={closeDrawer} />
        ) : (
          <div data-slot="cart-drawer-items">
            {items.map((item) => (
              <CartItemCard
                key={item.itemId}
                item={item}
                media={mediaByItemId[item.itemId] ?? null}
                compact
                mutatingItemId={mutatingAction?.itemId ?? null}
                globalBusy={isMutating}
                onUpdateQuantity={(id, nextQty) => {
                  void updateItemQuantity(id, nextQty);
                }}
                onRemoveItem={(id) => {
                  void removeItem(id);
                }}
                onNavigate={closeDrawer}
              />
            ))}
          </div>
        )}
      </div>
    </Drawer>
  );
}
