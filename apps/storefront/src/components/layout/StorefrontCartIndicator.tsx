"use client";

import * as React from "react";
import { AlertCircle, ShoppingBag } from "lucide-react";
import { Button } from "@commerceos/ui";
import { useCart } from "../cart/CartProvider";

export function StorefrontCartIndicator(): React.JSX.Element {
  const { cartStatus, totalUnits, isMutating, drawerOpen, openDrawer } = useCart();

  const isUnavailable = cartStatus === "UNAVAILABLE";
  const count = typeof totalUnits === "number" ? totalUnits : 0;
  const badgeText = count > 99 ? "99+" : String(count);

  const ariaLabel = isUnavailable
    ? "Shopping bag (service unavailable)"
    : isMutating
      ? `Shopping bag (updating, ${count} ${count === 1 ? "item" : "items"})`
      : count > 0
        ? `Shopping bag (${count} ${count === 1 ? "item" : "items"})`
        : "Shopping bag (empty)";

  return (
    <Button
      type="button"
      variant="ghost"
      size="md"
      aria-label={ariaLabel}
      aria-expanded={drawerOpen}
      data-slot="header-cart-indicator"
      data-cart-status={cartStatus}
      data-cart-count={isUnavailable ? "unknown" : String(count)}
      onClick={openDrawer}
      className="relative min-h-11 min-w-11 gap-1.5 px-2.5 sm:px-3"
    >
      <span className="relative inline-flex items-center justify-center">
        <ShoppingBag className="h-4 w-4 shrink-0" aria-hidden="true" />
        {isUnavailable ? (
          <AlertCircle
            className="absolute -right-2 -top-1.5 h-3.5 w-3.5 rounded-full bg-surface text-danger"
            aria-hidden="true"
          />
        ) : count > 0 ? (
          <span
            data-slot="header-cart-badge"
            className="cos-tabular absolute -right-2.5 -top-2 inline-flex min-w-[18px] items-center justify-center rounded-full bg-accent px-1 py-0.5 text-[10px] font-semibold leading-none text-on-accent"
          >
            {badgeText}
          </span>
        ) : null}
      </span>
      <span className="hidden text-sm font-medium sm:inline">Bag</span>
    </Button>
  );
}
