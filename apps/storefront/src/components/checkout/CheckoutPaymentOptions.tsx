"use client";

import * as React from "react";
import { Alert, Heading, Radio, RadioGroup, Text, formatMinorCurrency } from "@commerceos/ui";
import {
  readMoneyMinor,
  type CheckoutPaymentMethod,
  type CheckoutQuoteResponse,
  type CheckoutServiceabilityState,
} from "../../lib/checkout/checkout-contract";

export interface CheckoutPaymentOptionsProps {
  readonly paymentMethod: CheckoutPaymentMethod;
  readonly serviceability: CheckoutServiceabilityState;
  readonly currentQuote: CheckoutQuoteResponse | null;
  readonly isQuoteCurrent: boolean;
  readonly codRejectionReason: string | null;
  readonly disabled?: boolean;
  readonly onChangePaymentMethod: (method: CheckoutPaymentMethod) => void;
}

export function CheckoutPaymentOptions({
  paymentMethod,
  serviceability,
  currentQuote,
  isQuoteCurrent,
  codRejectionReason,
  disabled = false,
  onChangePaymentMethod,
}: CheckoutPaymentOptionsProps): React.JSX.Element {
  const codDisallowedByServiceability =
    serviceability.status === "SERVICEABLE" && !serviceability.codAvailable;
  const codDisabled = disabled || codDisallowedByServiceability;

  const codFeeMinor =
    currentQuote && isQuoteCurrent && currentQuote.paymentMethod === "COD"
      ? readMoneyMinor(currentQuote.codPayable)
      : null;

  return (
    <section
      aria-labelledby="checkout-payment-heading"
      data-slot="checkout-payment-options"
      className="space-y-3 rounded-[8px] border border-border bg-surface p-4 sm:p-6"
    >
      <div className="border-b border-border pb-3">
        <Heading as="h2" variant="section" id="checkout-payment-heading">
          5. Payment option
        </Heading>
        <Text variant="muted" className="text-xs">
          Select how you intend to pay. No payment session is opened until order placement (Phase
          8E.5).
        </Text>
      </div>

      <RadioGroup legend="Available payment methods" required>
        <Radio
          name="paymentMethod"
          value="PREPAID"
          checked={paymentMethod === "PREPAID"}
          disabled={disabled}
          onChange={() => onChangePaymentMethod("PREPAID")}
          label="Online Prepaid (UPI, Cards, Netbanking via Razorpay)"
          description="Razorpay payment checkout opens only after final order confirmation in the next phase."
        />

        <Radio
          name="paymentMethod"
          value="COD"
          checked={paymentMethod === "COD"}
          disabled={codDisabled}
          onChange={() => onChangePaymentMethod("COD")}
          label={
            codFeeMinor !== null
              ? `Cash on Delivery (COD) — COD payable: ${formatMinorCurrency(codFeeMinor, "INR")}`
              : "Cash on Delivery (COD)"
          }
          description={
            codDisallowedByServiceability
              ? "Cash on Delivery is unavailable for this PIN code. Use Online Prepaid payment."
              : "Eligibility, order value limits, and any COD handling fee are verified by the server quote."
          }
        />
      </RadioGroup>

      {codDisallowedByServiceability ? (
        <Alert tone="info" title="Prepaid-only delivery destination">
          <p>
            PIN {serviceability.postalCode} accepts Online Prepaid orders only. Select Online
            Prepaid to calculate your checkout quote.
          </p>
        </Alert>
      ) : null}

      {codRejectionReason && !codDisallowedByServiceability ? (
        <Alert tone="warning" title="Cash on Delivery eligibility check">
          <p>{codRejectionReason}</p>
        </Alert>
      ) : null}
    </section>
  );
}
