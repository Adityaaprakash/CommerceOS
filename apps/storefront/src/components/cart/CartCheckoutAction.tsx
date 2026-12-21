"use client";

import * as React from "react";
import Link from "next/link";
import { Button } from "@commerceos/ui";

export interface CartCheckoutActionProps {
  readonly disabledReason?: string | null;
  readonly isMutating?: boolean;
  readonly showViewBagLink?: boolean;
  readonly showContinueShoppingLink?: boolean;
  readonly onNavigate?: () => void;
}

export function CartCheckoutAction({
  disabledReason = null,
  isMutating = false,
  showViewBagLink = false,
  showContinueShoppingLink = false,
  onNavigate,
}: CartCheckoutActionProps): React.JSX.Element {
  const checkoutLabel = disabledReason
    ? disabledReason
    : isMutating
      ? "Updating bag…"
      : "Checkout available in next step";

  return (
    <div className="space-y-2.5" data-slot="cart-checkout-actions">
      <Button
        type="button"
        variant="primary"
        size="md"
        disabled
        data-slot="cart-checkout-cta"
        className="min-h-11 w-full justify-center"
      >
        {checkoutLabel}
      </Button>

      {showViewBagLink ? (
        <Button
          asChild
          variant="outline"
          size="md"
          className="min-h-11 w-full justify-center"
          onClick={onNavigate}
        >
          <Link href="/cart" prefetch={false}>
            View full bag
          </Link>
        </Button>
      ) : null}

      {showContinueShoppingLink ? (
        <Button
          asChild
          variant="outline"
          size="md"
          className="min-h-11 w-full justify-center"
          onClick={onNavigate}
        >
          <Link href="/products" prefetch={false}>
            Continue shopping
          </Link>
        </Button>
      ) : null}
    </div>
  );
}
