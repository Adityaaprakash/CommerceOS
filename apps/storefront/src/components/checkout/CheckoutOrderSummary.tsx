"use client";

import * as React from "react";
import { Divider, Heading, MediaFrame, PriceDisplay, Stack, Text } from "@commerceos/ui";
import type { CartSnapshot } from "../../lib/cart/cart-contract";
import { formatShopperVariantLabel, type CartItemMediaMap } from "../../lib/cart/cart-media";
import { readMoneyMinor, type CheckoutQuoteResponse } from "../../lib/checkout/checkout-contract";
import { CartItemConfiguration } from "../cart/CartItemConfiguration";

export interface CheckoutOrderSummaryProps {
  readonly cart: CartSnapshot;
  readonly mediaByItemId: CartItemMediaMap;
  readonly quote: CheckoutQuoteResponse | null;
  readonly isQuoteCurrent: boolean;
}

export function CheckoutOrderSummary({
  cart,
  mediaByItemId,
  quote,
  isQuoteCurrent,
}: CheckoutOrderSummaryProps): React.JSX.Element {
  const showAuthoritativeQuote = Boolean(quote && isQuoteCurrent);
  const quotedSubtotalMinor = showAuthoritativeQuote
    ? readMoneyMinor(quote?.merchandiseSubtotal)
    : cart.merchandiseSubtotal.amountMinor;
  const quotedDiscountMinor = showAuthoritativeQuote
    ? readMoneyMinor(quote?.merchandiseDiscount)
    : cart.discountTotal.amountMinor;
  const shippingBeforeMinor = showAuthoritativeQuote
    ? readMoneyMinor(quote?.shippingBeforeDiscount)
    : 0;
  const shippingDiscountMinor = showAuthoritativeQuote
    ? readMoneyMinor(quote?.shippingDiscount)
    : 0;
  const shippingPayableMinor = showAuthoritativeQuote ? readMoneyMinor(quote?.shippingPayable) : 0;
  const codPayableMinor = showAuthoritativeQuote ? readMoneyMinor(quote?.codPayable) : 0;
  const taxableMinor = showAuthoritativeQuote ? readMoneyMinor(quote?.totalTaxableAmount) : 0;
  const totalGstMinor = showAuthoritativeQuote
    ? readMoneyMinor(quote?.totalGst)
    : cart.estimatedTaxTotal.amountMinor;
  const grandTotalMinor = showAuthoritativeQuote ? readMoneyMinor(quote?.grandTotalPayable) : null;
  const gst = quote?.gstBreakdown;

  return (
    <aside
      aria-labelledby="checkout-summary-heading"
      data-slot="checkout-order-summary"
      className="rounded-[8px] border border-border bg-surface p-5 lg:sticky lg:top-24"
    >
      <Stack gap="md">
        <div className="flex items-center justify-between gap-2 border-b border-border pb-3">
          <Heading as="h2" variant="section" id="checkout-summary-heading">
            Order summary
          </Heading>
          <Text variant="muted" className="text-xs">
            {cart.totalUnits} {cart.totalUnits === 1 ? "item" : "items"}
          </Text>
        </div>

        <ul className="divide-y divide-border" data-slot="checkout-summary-items">
          {cart.items.map((item) => {
            const media = mediaByItemId[item.itemId];
            const variantLabel = formatShopperVariantLabel(
              item.optionSignature,
              media?.variantLabel,
            );
            return (
              <li key={item.itemId} className="flex gap-3 py-3 first:pt-0 last:pb-0">
                <div className="w-14 shrink-0">
                  <MediaFrame
                    src={media?.src ?? undefined}
                    alt={media?.alt ?? item.productTitle}
                    ratio="1/1"
                  />
                </div>
                <div className="min-w-0 flex-1 space-y-1">
                  <div className="flex items-start justify-between gap-2">
                    <Text className="text-sm font-medium leading-snug text-ink">
                      {item.productTitle}
                    </Text>
                    <PriceDisplay
                      amountMinor={item.lineSubtotal.amountMinor}
                      className="shrink-0 text-sm font-medium text-ink"
                    />
                  </div>
                  <Text variant="muted" className="text-xs">
                    {variantLabel ? `${variantLabel} · ` : ""}Qty {item.quantity}
                  </Text>
                  <CartItemConfiguration selections={item.selections} />
                </div>
              </li>
            );
          })}
        </ul>

        <Divider />

        <dl className="space-y-2 text-sm">
          <div className="flex items-center justify-between gap-3">
            <dt className="text-ink-muted">Merchandise subtotal</dt>
            <dd className="font-medium text-ink" data-slot="checkout-merchandise-subtotal">
              <PriceDisplay amountMinor={quotedSubtotalMinor} />
            </dd>
          </div>

          {quotedDiscountMinor > 0 ? (
            <div className="flex items-center justify-between gap-3 text-success">
              <dt>
                Coupon discount
                {(quote?.appliedCouponCode ?? cart.appliedCouponCode)
                  ? ` (${quote?.appliedCouponCode ?? cart.appliedCouponCode})`
                  : ""}
              </dt>
              <dd className="font-medium" data-slot="checkout-coupon-discount">
                -<PriceDisplay amountMinor={quotedDiscountMinor} />
              </dd>
            </div>
          ) : null}

          <div className="flex items-center justify-between gap-3">
            <dt className="text-ink-muted">Shipping</dt>
            <dd className="font-medium text-ink" data-slot="checkout-shipping-total">
              {showAuthoritativeQuote ? (
                shippingPayableMinor === 0 && shippingBeforeMinor > 0 ? (
                  <span className="inline-flex items-center gap-1.5">
                    <PriceDisplay
                      amountMinor={shippingBeforeMinor}
                      className="text-xs text-ink-muted line-through"
                    />
                    <span className="text-success">Free</span>
                  </span>
                ) : (
                  <PriceDisplay amountMinor={shippingPayableMinor} />
                )
              ) : (
                <Text variant="muted" className="text-xs">
                  Pending quote
                </Text>
              )}
            </dd>
          </div>

          {showAuthoritativeQuote && shippingDiscountMinor > 0 && shippingPayableMinor > 0 ? (
            <div className="flex items-center justify-between gap-3 text-success">
              <dt>Shipping discount</dt>
              <dd className="font-medium">
                -<PriceDisplay amountMinor={shippingDiscountMinor} />
              </dd>
            </div>
          ) : null}

          {showAuthoritativeQuote && codPayableMinor > 0 ? (
            <div className="flex items-center justify-between gap-3">
              <dt className="text-ink-muted">Cash on Delivery fee</dt>
              <dd className="font-medium text-ink" data-slot="checkout-cod-fee">
                <PriceDisplay amountMinor={codPayableMinor} />
              </dd>
            </div>
          ) : null}

          {showAuthoritativeQuote ? (
            <div className="flex items-center justify-between gap-3">
              <dt className="text-ink-muted">Taxable value</dt>
              <dd className="font-medium text-ink">
                <PriceDisplay amountMinor={taxableMinor} />
              </dd>
            </div>
          ) : (
            <div className="flex items-center justify-between gap-3">
              <dt className="text-ink-muted">Estimated GST</dt>
              <dd className="font-medium text-ink">
                <PriceDisplay amountMinor={totalGstMinor} />
              </dd>
            </div>
          )}
        </dl>

        {showAuthoritativeQuote ? (
          <div className="space-y-1 rounded-[6px] border border-border bg-surface-subtle p-2.5 text-xs">
            <div className="flex items-center justify-between gap-2 font-medium text-ink">
              <span>
                GST ({gst?.supplyType ?? "DOMESTIC"} ·{" "}
                {gst?.taxInclusivePricing ? "Tax-inclusive" : "Added to subtotal"})
              </span>
              <PriceDisplay amountMinor={totalGstMinor} />
            </div>
            {gst ? (
              <div className="flex flex-wrap gap-x-3 gap-y-0.5 text-ink-muted">
                {readMoneyMinor(gst.cgst) > 0 ? (
                  <span>
                    CGST: <PriceDisplay amountMinor={readMoneyMinor(gst.cgst)} />
                  </span>
                ) : null}
                {readMoneyMinor(gst.sgst) > 0 ? (
                  <span>
                    SGST: <PriceDisplay amountMinor={readMoneyMinor(gst.sgst)} />
                  </span>
                ) : null}
                {readMoneyMinor(gst.utgst) > 0 ? (
                  <span>
                    UTGST: <PriceDisplay amountMinor={readMoneyMinor(gst.utgst)} />
                  </span>
                ) : null}
                {readMoneyMinor(gst.igst) > 0 ? (
                  <span>
                    IGST: <PriceDisplay amountMinor={readMoneyMinor(gst.igst)} />
                  </span>
                ) : null}
                {totalGstMinor === 0 ? <span>Zero-rated / Exempt GST</span> : null}
              </div>
            ) : null}
          </div>
        ) : null}

        <Divider />

        <div className="flex items-baseline justify-between gap-3">
          <div>
            <Text className="text-base font-semibold text-ink">
              {showAuthoritativeQuote ? "Total payable" : "Estimated subtotal"}
            </Text>
            <Text variant="muted" className="text-xs">
              {showAuthoritativeQuote
                ? "Authoritative server quote total in INR"
                : "Calculate quote after address entry for final payable total"}
            </Text>
          </div>
          <PriceDisplay
            amountMinor={
              grandTotalMinor !== null ? grandTotalMinor : cart.estimatedGrandTotal.amountMinor
            }
            data-slot="checkout-grand-total"
            className="text-lg font-semibold text-ink"
          />
        </div>
      </Stack>
    </aside>
  );
}
