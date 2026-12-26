import { SurfaceCard } from "../../../components/layout/PagePrimitives";
import { getTimezoneShortLabel } from "../analytics-format";
import type { AnalyticsTimezoneValue } from "../api/analytics-api";

export function AnalyticsMetricDefinitions({
  formula,
  timezone,
  definitionVersion,
}: {
  readonly formula?: string;
  readonly timezone: AnalyticsTimezoneValue;
  readonly definitionVersion?: number;
}) {
  const tzLabel = getTimezoneShortLabel(timezone);
  const netSalesFormula =
    formula ??
    "merchandise_taxable_paise - recognized_product_refund_paise - cancelled_unrefunded_product_paise";

  return (
    <SurfaceCard
      title="Metric definitions & accounting rules"
      description={`Authoritative CommerceOS Phase 7E rollup specification (definition v${definitionVersion ?? 1} · ${tzLabel}).`}
    >
      <details className="group rounded-[8px] border border-border bg-surface-subtle/30 p-3" open>
        <summary className="cursor-pointer text-sm font-semibold text-ink focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus">
          How metrics are calculated and reconciled
        </summary>
        <dl className="mt-3 grid grid-cols-1 gap-3 text-xs text-ink-muted md:grid-cols-2">
          <div>
            <dt className="font-semibold text-ink">Net sales formula</dt>
            <dd className="mt-1 space-y-1">
              <p className="rounded bg-surface px-2 py-1 font-mono text-[11px] text-ink">
                {netSalesFormula}
              </p>
              <p>
                Calculated in integer paise. Daily net sales can be negative when a prior-day order
                is refunded or cancelled on a later date.
              </p>
            </dd>
          </div>
          <div>
            <dt className="font-semibold text-ink">Gross sales vs GMV</dt>
            <dd className="mt-1">
              GMV is the pre-discount merchandise item subtotal. Gross sales is the confirmed order
              grand total (after discounts, including shipping, COD fees, and GST).
            </dd>
          </div>
          <div>
            <dt className="font-semibold text-ink">Orders vs payment capture vs COD cash</dt>
            <dd className="mt-1">
              Confirmed prepaid and COD orders count in Eligible orders and Gross sales on order
              confirmation. Prepaid capture records gateway inflows separately. COD cash collected
              records offline settlements separately — COD due is never treated as collected cash.
            </dd>
          </div>
          <div>
            <dt className="font-semibold text-ink">Refunds vs credit notes</dt>
            <dd className="mt-1">
              Only succeeded refund settlements deduct from net sales (ex-tax product component).
              Credit note issuances link to dispatch invoices and do not double-deduct revenue.
            </dd>
          </div>
          <div>
            <dt className="font-semibold text-ink">Exclusions & deduplication</dt>
            <dd className="mt-1">
              Test orders, pending-payment orders, expired checkouts, and non-financial lifecycle
              events are excluded from sales totals. Equal-price replacement orders are tracked
              separately. Outbox events are deduplicated atomically by deterministic keys.
            </dd>
          </div>
          <div>
            <dt className="font-semibold text-ink">Timezone buckets ({tzLabel})</dt>
            <dd className="mt-1">
              Events are bucketed server-side into half-open 24-hour calendar windows in{" "}
              <span className="font-mono">{timezone}</span>. Late-arriving events mark affected
              buckets dirty for worker recomputation.
            </dd>
          </div>
        </dl>
        <p className="mt-3 border-t border-border/70 pt-2 text-[11px] text-ink-subtle">
          Informational operational reporting only — not statutory GST filing, accounting, or legal
          advice.
        </p>
      </details>
    </SurfaceCard>
  );
}
