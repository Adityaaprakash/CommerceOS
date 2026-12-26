import type { MerchantAnalyticsResponse } from "@commerceos/api-client";
import { Badge } from "@commerceos/ui";
import { SurfaceCard } from "../../../components/layout/PagePrimitives";
import {
  ANALYTICS_KPI_DEFINITIONS,
  formatAnalyticsDayLabel,
  formatAnalyticsMoney,
  getTimezoneShortLabel,
} from "../analytics-format";
import type { AnalyticsTimezoneValue } from "../api/analytics-api";

export function AnalyticsKpiGrid({
  data,
  timezone,
}: {
  readonly data: MerchantAnalyticsResponse;
  readonly timezone: AnalyticsTimezoneValue;
}) {
  const summary = data.summary;
  const currency = data.currency ?? "INR";
  const tzLabel = getTimezoneShortLabel(timezone);
  const windowLabel = `${formatAnalyticsDayLabel(data.startDate ?? "", { includeYear: true })} – ${formatAnalyticsDayLabel(data.endDate ?? "", { includeYear: true })} (${tzLabel})`;

  const eligibleOrders = summary?.eligibleOrderCount ?? 0;
  const prepaidOrders = summary?.prepaidOrderCount ?? 0;
  const codOrders = summary?.codOrderCount ?? 0;
  const cancelledOrders = summary?.cancelledOrderCount ?? 0;
  const replacementOrders = summary?.replacementOrderCount ?? 0;
  const netSalesPaise = summary?.netSalesPaise ?? 0;
  const grossSalesPaise = summary?.grossSalesPaise ?? 0;
  const aovGrossPaise = summary?.averageOrderValueGrossPaise ?? 0;

  const cards: readonly {
    readonly def: (typeof ANALYTICS_KPI_DEFINITIONS)[number];
    readonly value: string;
    readonly context: string;
  }[] = [
    {
      def: ANALYTICS_KPI_DEFINITIONS[0]!,
      value: formatAnalyticsMoney(netSalesPaise, currency),
      context:
        netSalesPaise < 0
          ? "Negative net sales from refunds/cancellations exceeding day sales"
          : `Merchandise taxable less refunds & unrefunded cancels`,
    },
    {
      def: ANALYTICS_KPI_DEFINITIONS[1]!,
      value: formatAnalyticsMoney(grossSalesPaise, currency),
      context: `Incl. shipping, COD fees & tax · GMV ${formatAnalyticsMoney(summary?.grossMerchandiseValuePaise, currency)}`,
    },
    {
      def: ANALYTICS_KPI_DEFINITIONS[2]!,
      value: String(eligibleOrders),
      context: `${prepaidOrders} prepaid · ${codOrders} COD · ${cancelledOrders} cancelled · ${replacementOrders} repl. excl.`,
    },
    {
      def: ANALYTICS_KPI_DEFINITIONS[3]!,
      value: formatAnalyticsMoney(aovGrossPaise, currency),
      context: `Merchandise AOV ${formatAnalyticsMoney(summary?.averageOrderValueMerchandisePaise, currency)}`,
    },
  ];

  return (
    <div className="space-y-6">
      <section aria-label="Key performance indicators">
        <div className="mb-3 flex flex-wrap items-center justify-between gap-2">
          <p className="text-xs font-medium text-ink-muted">
            Authoritative backend rollup · {windowLabel}
          </p>
          <Badge tone="neutral">Def v{data.definitionVersion ?? 1}</Badge>
        </div>

        <div className="grid grid-cols-1 gap-4 sm:grid-cols-2 xl:grid-cols-4">
          {cards.map(({ def, value, context }) => (
            <article
              key={def.id}
              className="flex flex-col justify-between rounded-[10px] border border-border bg-surface p-4 shadow-xs"
            >
              <div>
                <h2 className="text-xs font-semibold uppercase tracking-[0.04em] text-ink-muted">
                  {def.title}
                </h2>
                <p
                  className="mt-2 font-mono text-2xl font-semibold tabular-nums tracking-tight text-ink"
                  data-testid={`kpi-${def.id}`}
                >
                  {value}
                </p>
              </div>
              <div className="mt-3 space-y-1 border-t border-border/70 pt-2.5">
                <p className="text-xs text-ink-muted">{context}</p>
                <p className="text-[11px] leading-relaxed text-ink-subtle">{def.shortDefinition}</p>
              </div>
            </article>
          ))}
        </div>
      </section>

      <SurfaceCard
        title="Financial & settlement breakdown"
        description="Reconciled identically from materialized daily metrics. COD due counts toward confirmed sales, separate from collected cash."
      >
        <dl className="grid grid-cols-1 gap-3 text-sm sm:grid-cols-2 lg:grid-cols-4">
          <BreakdownItem
            label="GMV (item subtotal)"
            value={formatAnalyticsMoney(summary?.grossMerchandiseValuePaise, currency)}
          />
          <BreakdownItem
            label="Discounts applied"
            value={formatAnalyticsMoney(summary?.discountsPaise, currency)}
          />
          <BreakdownItem
            label="Merchandise taxable"
            value={formatAnalyticsMoney(summary?.merchandiseTaxablePaise, currency)}
          />
          <BreakdownItem
            label="Shipping charges"
            value={formatAnalyticsMoney(summary?.shippingPaise, currency)}
          />
          <BreakdownItem
            label="COD fees"
            value={formatAnalyticsMoney(summary?.codFeePaise, currency)}
          />
          <BreakdownItem
            label="GST / tax collected"
            value={formatAnalyticsMoney(summary?.taxPaise, currency)}
          />
          <BreakdownItem
            label="Prepaid captured"
            value={formatAnalyticsMoney(summary?.capturedPaymentPaise, currency)}
          />
          <BreakdownItem
            label="COD cash collected"
            value={formatAnalyticsMoney(summary?.codCollectedPaise, currency)}
          />
          <BreakdownItem
            label="Successful refunds (gross)"
            value={formatAnalyticsMoney(summary?.successfulRefundPaise, currency)}
          />
          <BreakdownItem
            label="Recognized product refunds"
            value={formatAnalyticsMoney(summary?.recognizedProductRefundPaise, currency)}
          />
          <BreakdownItem
            label="Cancelled unrefunded product"
            value={formatAnalyticsMoney(summary?.cancelledUnrefundedProductPaise, currency)}
          />
          <BreakdownItem
            label="Units sold / refund count"
            value={`${summary?.unitsSold ?? 0} units · ${summary?.refundCount ?? 0} refunds`}
          />
        </dl>
      </SurfaceCard>
    </div>
  );
}

function BreakdownItem({ label, value }: { readonly label: string; readonly value: string }) {
  return (
    <div className="rounded-[8px] border border-border bg-surface-subtle/40 px-3 py-2.5">
      <dt className="text-xs text-ink-muted">{label}</dt>
      <dd className="mt-1 font-mono text-sm font-semibold tabular-nums text-ink">{value}</dd>
    </div>
  );
}
