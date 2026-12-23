"use client";

import * as React from "react";
import Link from "next/link";
import { Badge, MediaFrame, formatMinorCurrency } from "@commerceos/ui";
import type { CartItemModel } from "../../lib/cart/cart-contract";
import { formatShopperVariantLabel, type CartItemMedia } from "../../lib/cart/cart-media";
import { normalizeContentSlug } from "../../lib/storefront/presentation";
import { buildProductDetailHref } from "../../lib/storefront/product-presentation";
import { CartItemConfiguration } from "./CartItemConfiguration";
import { CartQuantityControl } from "./CartQuantityControl";
import { CartRemoveAction } from "./CartRemoveAction";

export interface CartItemCardProps {
  readonly item: CartItemModel;
  readonly media?: CartItemMedia | null;
  readonly compact?: boolean;
  readonly mutatingItemId?: string | null;
  readonly globalBusy?: boolean;
  readonly onUpdateQuantity: (itemId: string, nextQuantity: number) => void;
  readonly onRemoveItem: (itemId: string) => void;
  readonly onNavigate?: () => void;
}

export function CartItemCard({
  item,
  media = null,
  compact = false,
  mutatingItemId = null,
  globalBusy = false,
  onUpdateQuantity,
  onRemoveItem,
  onNavigate,
}: CartItemCardProps): React.JSX.Element {
  const validSlug = normalizeContentSlug(item.productSlug);
  const baseHref = validSlug ? buildProductDetailHref(validSlug) : null;
  const href =
    baseHref && item.available && item.sku
      ? `${baseHref}?sku=${encodeURIComponent(item.sku)}`
      : baseHref;

  const isThisItemPending = mutatingItemId === item.itemId;
  const controlsDisabled = globalBusy && !isThisItemPending;

  const availabilityBadge = !item.available ? (
    <Badge tone="warning" data-slot="cart-item-unavailable-badge">
      {item.availableQuantity > 0
        ? `Only ${item.availableQuantity} available`
        : "Currently unavailable"}
    </Badge>
  ) : null;

  const variantLabel = formatShopperVariantLabel(item.optionSignature, media?.variantLabel);

  return (
    <article
      data-slot="cart-item-card"
      data-item-id={item.itemId}
      data-variant-id={item.variantId}
      data-available={item.available ? "true" : "false"}
      className={
        compact
          ? "flex gap-3 border-b border-border py-4 last:border-b-0"
          : "flex flex-col gap-4 rounded-[8px] border border-border bg-surface p-4 sm:flex-row sm:gap-5 sm:p-5"
      }
    >
      <div className={compact ? "w-20 shrink-0" : "w-24 shrink-0 sm:w-28"}>
        <MediaFrame
          src={media?.src ?? null}
          alt={media?.alt ?? item.productTitle}
          ratio="4/5"
          loading="lazy"
          className="border-border/70"
        />
      </div>

      <div className="flex min-w-0 flex-1 flex-col justify-between gap-3">
        <div className="flex flex-col gap-2 sm:flex-row sm:items-start sm:justify-between sm:gap-4">
          <div className="min-w-0 space-y-1">
            {href ? (
              <Link
                href={href}
                prefetch={false}
                onClick={onNavigate}
                className="block break-words text-sm font-semibold text-ink underline-offset-4 hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus sm:text-base"
              >
                {item.productTitle}
              </Link>
            ) : (
              <p className="break-words text-sm font-semibold text-ink sm:text-base">
                {item.productTitle}
              </p>
            )}

            <div className="flex flex-wrap items-center gap-x-3 gap-y-1 text-xs text-ink-muted">
              {variantLabel ? <span className="break-words">{variantLabel}</span> : null}
              {item.sku ? <span className="text-ink-subtle">SKU {item.sku}</span> : null}
            </div>

            {availabilityBadge ? <div className="pt-0.5">{availabilityBadge}</div> : null}

            <CartItemConfiguration selections={item.selections} />
          </div>

          <div className="flex shrink-0 flex-row items-baseline justify-between gap-2 sm:flex-col sm:items-end sm:text-right">
            <span
              data-slot="cart-item-line-total"
              className="cos-tabular text-sm font-semibold text-ink sm:text-base"
            >
              {item.available
                ? formatMinorCurrency(item.lineSubtotal.amountMinor, "INR")
                : "Unavailable"}
            </span>
            {item.available ? (
              <span className="cos-tabular text-xs text-ink-subtle">
                {formatMinorCurrency(item.configuredUnitPrice.amountMinor, "INR")} each
              </span>
            ) : null}
            {item.available && item.lineDiscount.amountMinor > 0 ? (
              <span className="cos-tabular text-xs text-success">
                −{formatMinorCurrency(item.lineDiscount.amountMinor, "INR")} discount
              </span>
            ) : null}
          </div>
        </div>

        <div className="flex flex-wrap items-center justify-between gap-3 pt-1">
          <CartQuantityControl
            itemId={item.itemId}
            productTitle={item.productTitle}
            quantity={item.quantity}
            available={item.available}
            availableQuantity={item.availableQuantity}
            pending={isThisItemPending}
            disabled={controlsDisabled}
            onUpdateQuantity={(nextQty) => onUpdateQuantity(item.itemId, nextQty)}
          />

          <CartRemoveAction
            itemId={item.itemId}
            productTitle={item.productTitle}
            sku={item.sku}
            pending={isThisItemPending}
            disabled={controlsDisabled}
            onRemove={() => onRemoveItem(item.itemId)}
          />
        </div>
      </div>
    </article>
  );
}
