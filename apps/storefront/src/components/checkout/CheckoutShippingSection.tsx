"use client";

import * as React from "react";
import { Alert, Badge, Button, Heading, PriceDisplay, Text } from "@commerceos/ui";
import {
  readMoneyMinor,
  type CheckoutQuoteResponse,
  type CheckoutServiceabilityState,
} from "../../lib/checkout/checkout-contract";

export interface CheckoutShippingSectionProps {
  readonly activePostalCode: string;
  readonly serviceability: CheckoutServiceabilityState;
  readonly currentQuote: CheckoutQuoteResponse | null;
  readonly isQuoteCurrent: boolean;
  readonly onCheckServiceability: (postalCode: string) => void;
}

export function CheckoutShippingSection({
  activePostalCode,
  serviceability,
  currentQuote,
  isQuoteCurrent,
  onCheckServiceability,
}: CheckoutShippingSectionProps): React.JSX.Element {
  const quoteShippingMinor = currentQuote ? readMoneyMinor(currentQuote.shippingPayable) : null;
  const quoteShippingBeforeMinor = currentQuote
    ? readMoneyMinor(currentQuote.shippingBeforeDiscount)
    : null;
  const quoteShippingDiscountMinor = currentQuote
    ? readMoneyMinor(currentQuote.shippingDiscount)
    : 0;

  return (
    <section
      aria-labelledby="checkout-shipping-heading"
      data-slot="checkout-shipping-section"
      className="space-y-3 rounded-[8px] border border-border bg-surface p-4 sm:p-6"
    >
      <div className="flex flex-wrap items-center justify-between gap-2 border-b border-border pb-3">
        <div>
          <Heading as="h2" variant="section" id="checkout-shipping-heading">
            3. Delivery &amp; shipping
          </Heading>
          <Text variant="muted" className="text-xs">
            Shipping availability and rates come directly from the storefront merchant zone rules.
          </Text>
        </div>
        {activePostalCode.trim().length === 6 ? (
          <Button
            type="button"
            variant="outline"
            size="sm"
            disabled={serviceability.status === "CHECKING"}
            onClick={() => onCheckServiceability(activePostalCode)}
            data-slot="checkout-check-pin"
          >
            {serviceability.status === "CHECKING" ? "Checking PIN…" : "Re-check PIN"}
          </Button>
        ) : null}
      </div>

      {serviceability.status === "IDLE" || serviceability.status === "INVALID_PIN" ? (
        <div
          data-slot="checkout-serviceability-status"
          className="rounded-[6px] border border-border bg-surface-subtle p-3"
        >
          <Text variant="muted" className="text-sm">
            {serviceability.message ??
              "Enter a 6-digit Indian PIN code above to verify merchant delivery availability."}
          </Text>
        </div>
      ) : null}

      {serviceability.status === "CHECKING" ? (
        <div
          data-slot="checkout-serviceability-status"
          className="rounded-[6px] border border-border bg-surface-subtle p-3"
        >
          <Text variant="muted" className="text-sm">
            Checking merchant delivery zones for PIN {serviceability.postalCode ?? activePostalCode}
            …
          </Text>
        </div>
      ) : null}

      {serviceability.status === "UNSERVICEABLE" ? (
        <Alert
          tone="danger"
          title={`PIN ${serviceability.postalCode ?? activePostalCode} is not serviceable`}
        >
          <p>
            {serviceability.message ??
              "This merchant does not currently deliver to the entered PIN code. Update your postal code to continue."}
          </p>
        </Alert>
      ) : null}

      {serviceability.status === "PROVIDER_UNAVAILABLE" ? (
        <Alert tone="warning" title="Delivery serviceability check unavailable">
          <p>{serviceability.message ?? "Unable to check PIN availability right now."}</p>
        </Alert>
      ) : null}

      {serviceability.status === "SERVICEABLE" ? (
        <div
          data-slot="checkout-serviceability-status"
          className="flex flex-wrap items-center justify-between gap-3 rounded-[6px] border border-border bg-surface-subtle p-3.5"
        >
          <div className="space-y-1">
            <div className="flex flex-wrap items-center gap-2">
              <Text className="text-sm font-medium text-ink">Standard Merchant Dispatch</Text>
              <Badge tone="success">PIN {serviceability.postalCode} serviceable</Badge>
              <Badge tone={serviceability.codAvailable ? "info" : "neutral"}>
                {serviceability.codAvailable ? "COD & Prepaid eligible" : "Prepaid only"}
              </Badge>
            </div>
            <Text variant="muted" className="text-xs">
              {currentQuote && isQuoteCurrent
                ? quoteShippingDiscountMinor > 0
                  ? `Free or discounted shipping applied for this quote (${quoteShippingBeforeMinor !== null ? "discount deducted from zone rate" : "updated rate"}).`
                  : "Authoritative shipping rate locked for this quote."
                : "Exact shipping charge is computed when you generate your checkout quote."}
            </Text>
          </div>

          <div className="text-right">
            {currentQuote && isQuoteCurrent && quoteShippingMinor !== null ? (
              <div className="flex flex-col items-end">
                {quoteShippingDiscountMinor > 0 && quoteShippingBeforeMinor !== null ? (
                  <PriceDisplay
                    amountMinor={quoteShippingBeforeMinor}
                    className="text-xs text-ink-muted line-through"
                  />
                ) : null}
                <PriceDisplay
                  amountMinor={quoteShippingMinor}
                  className="text-sm font-semibold text-ink"
                />
              </div>
            ) : (
              <Text variant="muted" className="text-xs">
                Calculated on quote
              </Text>
            )}
          </div>
        </div>
      ) : null}
    </section>
  );
}
