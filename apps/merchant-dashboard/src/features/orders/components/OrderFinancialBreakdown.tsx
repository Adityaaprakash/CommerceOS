import type {
  MerchantOrderDetailResponse,
  OrderPaymentSummaryResponse,
} from "@commerceos/api-client";
import { Alert } from "@commerceos/ui";
import { SurfaceCard } from "../../../components/layout/PagePrimitives";
import { formatOrderMoney } from "../order-format";

function MoneyRow({
  label,
  value,
  emphasize = false,
  negative = false,
  currency,
}: {
  readonly label: string;
  readonly value: number | undefined;
  readonly emphasize?: boolean;
  readonly negative?: boolean;
  readonly currency: string;
}) {
  const numeric = typeof value === "number" && Number.isSafeInteger(value) ? value : 0;
  const formatted =
    negative && numeric > 0
      ? `−${formatOrderMoney(numeric, currency)}`
      : formatOrderMoney(numeric, currency);
  return (
    <div
      className={
        emphasize
          ? "flex items-center justify-between gap-4 border-t border-border pt-2.5 text-sm font-semibold text-ink"
          : "flex items-center justify-between gap-4 text-sm"
      }
    >
      <dt className={emphasize ? "text-ink" : "text-ink-muted"}>{label}</dt>
      <dd className="whitespace-nowrap font-mono tabular-nums text-ink">{formatted}</dd>
    </div>
  );
}

export function OrderFinancialBreakdown({
  order,
  canViewFinancials,
  paymentSummary,
}: {
  readonly order: MerchantOrderDetailResponse;
  readonly canViewFinancials: boolean;
  readonly paymentSummary: OrderPaymentSummaryResponse | undefined;
}) {
  const currency = order.currency ?? "INR";

  if (!canViewFinancials) {
    return (
      <SurfaceCard
        title="Financial breakdown"
        description="Restricted to roles with order financial visibility (ORDER_VIEW)."
      >
        <Alert tone="info" title="Financial details restricted">
          Your workspace role can inspect fulfilment progress for this order, but payment totals,
          tax breakdowns, COD reconciliation, and invoices require ORDER_VIEW permission.
        </Alert>
      </SurfaceCard>
    );
  }

  const capturedPaise = (paymentSummary?.transactions ?? [])
    .filter(
      (tx) =>
        tx.type === "CAPTURE" &&
        (tx.commercialStatus === "CONFIRMED_ORDER" ||
          tx.commercialStatus === "LATE_CAPTURE_RECOVERED"),
    )
    .reduce((sum, tx) => sum + (tx.amountPaise ?? 0), 0);

  const refundedPaise = (paymentSummary?.refunds ?? [])
    .filter((ref) => ref.status === "SUCCEEDED")
    .reduce((sum, ref) => sum + (ref.amountPaise ?? 0), 0);

  const policy = order.policy;

  return (
    <SurfaceCard
      title="Financial breakdown"
      description="Authoritative backend snapshot totals in integer paise. Frontend does not recompute GST or totals."
    >
      <dl className="space-y-2">
        <MoneyRow label="Merchandise subtotal" value={order.subtotalPaise} currency={currency} />
        {(order.discountPaise ?? 0) > 0 ? (
          <MoneyRow
            label={policy?.couponCode ? `Discount (${policy.couponCode})` : "Discount"}
            value={order.discountPaise}
            negative
            currency={currency}
          />
        ) : (
          <MoneyRow label="Discount" value={0} currency={currency} />
        )}
        <MoneyRow label="Shipping" value={order.shippingPaise} currency={currency} />
        {(order.shippingDiscountPaise ?? 0) > 0 ? (
          <MoneyRow
            label="Shipping discount"
            value={order.shippingDiscountPaise}
            negative
            currency={currency}
          />
        ) : null}
        {(order.codFeePaise ?? 0) > 0 || order.paymentMethod === "COD" ? (
          <MoneyRow label="COD fee" value={order.codFeePaise} currency={currency} />
        ) : null}
        <div className="border-t border-border pt-2" />
        <MoneyRow label="Taxable amount" value={order.taxablePaise} currency={currency} />
        {(order.cgstPaise ?? 0) > 0 ? (
          <MoneyRow label="CGST" value={order.cgstPaise} currency={currency} />
        ) : null}
        {(order.sgstPaise ?? 0) > 0 ? (
          <MoneyRow label="SGST" value={order.sgstPaise} currency={currency} />
        ) : null}
        {(order.utgstPaise ?? 0) > 0 ? (
          <MoneyRow label="UTGST" value={order.utgstPaise} currency={currency} />
        ) : null}
        {(order.igstPaise ?? 0) > 0 ? (
          <MoneyRow label="IGST" value={order.igstPaise} currency={currency} />
        ) : null}
        <MoneyRow label="Total tax" value={order.taxPaise} currency={currency} />
        <MoneyRow label="Grand total" value={order.grandTotalPaise} emphasize currency={currency} />
      </dl>

      {paymentSummary ? (
        <dl className="mt-4 space-y-1.5 border-t border-border pt-3 text-xs">
          <div className="flex items-center justify-between gap-4">
            <dt className="text-ink-muted">Captured (from loaded transactions)</dt>
            <dd className="font-mono tabular-nums text-ink">
              {formatOrderMoney(capturedPaise, currency)}
            </dd>
          </div>
          <div className="flex items-center justify-between gap-4">
            <dt className="text-ink-muted">Refunded (succeeded records)</dt>
            <dd className="font-mono tabular-nums text-ink">
              {formatOrderMoney(refundedPaise, currency)}
            </dd>
          </div>
          {order.paymentMethod === "COD" && paymentSummary.codCollection ? (
            <div className="flex items-center justify-between gap-4">
              <dt className="text-ink-muted">COD collected</dt>
              <dd className="font-mono tabular-nums text-ink">
                {formatOrderMoney(paymentSummary.codCollection.collectedAmountPaise ?? 0, currency)}
              </dd>
            </div>
          ) : null}
        </dl>
      ) : null}

      {policy ? (
        <dl className="mt-4 grid grid-cols-2 gap-x-4 gap-y-2 border-t border-border pt-3 text-xs">
          <div>
            <dt className="text-ink-muted">Supply type</dt>
            <dd className="font-medium text-ink">{policy.supplyType ?? "—"}</dd>
          </div>
          <div>
            <dt className="text-ink-muted">GST registration</dt>
            <dd className="font-medium text-ink">{policy.gstRegistrationType ?? "—"}</dd>
          </div>
          <div>
            <dt className="text-ink-muted">Origin state</dt>
            <dd className="font-medium text-ink">{policy.originStateCode ?? "—"}</dd>
          </div>
          <div>
            <dt className="text-ink-muted">Pricing mode</dt>
            <dd className="font-medium text-ink">
              {policy.taxInclusivePricing === undefined
                ? "—"
                : policy.taxInclusivePricing
                  ? "Tax-inclusive"
                  : "Tax-exclusive"}
            </dd>
          </div>
        </dl>
      ) : null}
    </SurfaceCard>
  );
}
