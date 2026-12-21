import { Badge, Divider, formatMinorCurrency } from "@commerceos/ui";
import type { CartSnapshot } from "../../lib/cart/cart-contract";

export interface CartPriceSummaryProps {
  readonly cart: CartSnapshot;
  readonly compact?: boolean;
}

export function CartPriceSummary({
  cart,
  compact = false,
}: CartPriceSummaryProps): React.JSX.Element {
  const hasDiscount = cart.discountTotal.amountMinor > 0;
  const hasEstimatedTax = cart.estimatedTaxTotal.amountMinor > 0;

  return (
    <div data-slot="cart-price-summary" className="space-y-3">
      <dl className="space-y-2 text-sm">
        <div className="flex items-baseline justify-between gap-3">
          <dt className="text-ink-muted">
            Bag subtotal ({cart.totalUnits} {cart.totalUnits === 1 ? "unit" : "units"})
          </dt>
          <dd data-slot="cart-merchandise-subtotal" className="cos-tabular font-medium text-ink">
            {formatMinorCurrency(cart.merchandiseSubtotal.amountMinor, "INR")}
          </dd>
        </div>

        {hasDiscount ? (
          <div className="flex items-baseline justify-between gap-3">
            <dt className="flex items-center gap-1.5 text-ink-muted">
              <span>Discounts</span>
              {cart.coupon?.appliedCode ? (
                <Badge tone="success">{cart.coupon.appliedCode}</Badge>
              ) : null}
            </dt>
            <dd data-slot="cart-discount-total" className="cos-tabular font-medium text-success">
              −{formatMinorCurrency(cart.discountTotal.amountMinor, "INR")}
            </dd>
          </div>
        ) : null}

        {hasEstimatedTax ? (
          <div className="flex items-baseline justify-between gap-3">
            <dt className="text-ink-muted">Estimated tax (preview)</dt>
            <dd data-slot="cart-estimated-tax" className="cos-tabular font-medium text-ink">
              {formatMinorCurrency(cart.estimatedTaxTotal.amountMinor, "INR")}
            </dd>
          </div>
        ) : null}
      </dl>

      <Divider />

      <div className="flex items-baseline justify-between gap-3">
        <span className="text-base font-semibold text-ink">
          {hasEstimatedTax ? "Estimated bag total" : "Subtotal"}
        </span>
        <span
          data-slot="cart-estimated-total"
          className="cos-tabular text-lg font-semibold text-ink"
        >
          {formatMinorCurrency(cart.estimatedGrandTotal.amountMinor, "INR")}
        </span>
      </div>

      {!compact ? (
        <p className="text-xs leading-relaxed text-ink-subtle">
          Shipping charges, final destination taxes, and payment eligibility are calculated
          server-side at checkout.
        </p>
      ) : (
        <p className="text-xs text-ink-subtle">Shipping and final taxes calculated at checkout.</p>
      )}
    </div>
  );
}
