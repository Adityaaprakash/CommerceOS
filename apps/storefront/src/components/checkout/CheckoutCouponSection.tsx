"use client";

import * as React from "react";
import {
  Alert,
  Badge,
  Button,
  Field,
  Heading,
  Input,
  Text,
  formatMinorCurrency,
} from "@commerceos/ui";
import type { CartCouponModel } from "../../lib/cart/cart-contract";
import { normalizeCouponCodeInput } from "../../lib/checkout/checkout-validation";

export interface CheckoutCouponSectionProps {
  readonly appliedCouponCode: string | null;
  readonly coupon: CartCouponModel | null;
  readonly isMutating: boolean;
  readonly couponError: string | null;
  readonly onApplyCoupon: (code: string) => Promise<boolean>;
  readonly onRemoveCoupon: () => Promise<boolean>;
  readonly onClearCouponError: () => void;
}

export function CheckoutCouponSection({
  appliedCouponCode,
  coupon,
  isMutating,
  couponError,
  onApplyCoupon,
  onRemoveCoupon,
  onClearCouponError,
}: CheckoutCouponSectionProps): React.JSX.Element {
  const [draftCode, setDraftCode] = React.useState("");
  const [localError, setLocalError] = React.useState<string | null>(null);

  const effectiveError = couponError ?? localError;

  const handleApply = React.useCallback(async () => {
    const check = normalizeCouponCodeInput(draftCode);
    if (!check.valid || !check.normalizedCode) {
      setLocalError(check.error ?? "Invalid coupon code.");
      return;
    }
    setLocalError(null);
    onClearCouponError();
    const ok = await onApplyCoupon(check.normalizedCode);
    if (ok) {
      setDraftCode("");
    }
  }, [draftCode, onApplyCoupon, onClearCouponError]);

  const handleRemove = React.useCallback(async () => {
    setLocalError(null);
    onClearCouponError();
    await onRemoveCoupon();
  }, [onRemoveCoupon, onClearCouponError]);

  return (
    <section
      aria-labelledby="checkout-coupon-heading"
      data-slot="checkout-coupon-section"
      className="space-y-3 rounded-[8px] border border-border bg-surface p-4 sm:p-6"
    >
      <div className="border-b border-border pb-3">
        <Heading as="h2" variant="section" id="checkout-coupon-heading">
          4. Coupon code
        </Heading>
        <Text variant="muted" className="text-xs">
          Authoritative coupon validation is evaluated server-side without consuming usage until
          order placement.
        </Text>
      </div>

      {appliedCouponCode ? (
        <div
          data-slot="checkout-applied-coupon"
          className="flex flex-wrap items-center justify-between gap-3 rounded-[6px] border border-border bg-surface-subtle p-3.5"
        >
          <div className="space-y-1">
            <div className="flex flex-wrap items-center gap-2">
              <Text className="font-mono text-sm font-semibold text-ink">{appliedCouponCode}</Text>
              <Badge tone={coupon?.eligible !== false ? "success" : "warning"}>
                {coupon?.eligible !== false ? "Applied" : "Ineligible"}
              </Badge>
            </div>
            {coupon?.eligible && coupon.discountType === "FREE_SHIPPING" ? (
              <Text variant="muted" className="text-xs">
                Free shipping benefit applied on checkout quote.
              </Text>
            ) : coupon?.eligible && coupon.discountAmount.amountMinor > 0 ? (
              <Text variant="muted" className="text-xs">
                Estimated merchandise discount:{" "}
                {formatMinorCurrency(coupon.discountAmount.amountMinor, "INR")}
              </Text>
            ) : coupon?.rejectionReason ? (
              <Text className="text-xs text-warning">{coupon.rejectionReason}</Text>
            ) : null}
          </div>

          <Button
            type="button"
            variant="outline"
            size="sm"
            disabled={isMutating}
            onClick={() => {
              void handleRemove();
            }}
            data-slot="checkout-remove-coupon"
            className="min-h-11"
          >
            Remove coupon
          </Button>
        </div>
      ) : null}

      <div className="flex flex-col gap-2 sm:flex-row sm:items-end">
        <div className="min-w-0 flex-1">
          <Field label="Enter promo code" error={effectiveError} disabled={isMutating}>
            <Input
              name="couponCode"
              value={draftCode}
              maxLength={32}
              disabled={isMutating}
              placeholder="e.g. WELCOME10"
              onChange={(e) => {
                setDraftCode(e.target.value);
                if (localError) {
                  setLocalError(null);
                }
                if (couponError) {
                  onClearCouponError();
                }
              }}
              onKeyDown={(e) => {
                if (e.key === "Enter") {
                  e.preventDefault();
                  void handleApply();
                }
              }}
            />
          </Field>
        </div>

        <Button
          type="button"
          variant="outline"
          size="md"
          disabled={isMutating || draftCode.trim().length === 0}
          onClick={() => {
            void handleApply();
          }}
          data-slot="checkout-apply-coupon"
          className="min-h-11 shrink-0"
        >
          {isMutating ? "Applying…" : appliedCouponCode ? "Replace coupon" : "Apply coupon"}
        </Button>
      </div>

      {coupon && !coupon.eligible && coupon.rejectionReason ? (
        <Alert tone="warning" title="Coupon eligibility note">
          <p>{coupon.rejectionReason}</p>
        </Alert>
      ) : null}
    </section>
  );
}
