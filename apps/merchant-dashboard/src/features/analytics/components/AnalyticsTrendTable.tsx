import type { AnalyticsDailyPoint } from "@commerceos/api-client";
import {
  formatAnalyticsDayLabel,
  formatAnalyticsMoney,
  getTimezoneShortLabel,
} from "../analytics-format";
import type { AnalyticsTimezoneValue } from "../api/analytics-api";

export function AnalyticsTrendTable({
  dailyTrend,
  timezone,
  currency,
}: {
  readonly dailyTrend: readonly AnalyticsDailyPoint[];
  readonly timezone: AnalyticsTimezoneValue;
  readonly currency: string;
}) {
  const tzLabel = getTimezoneShortLabel(timezone);

  return (
    <div className="overflow-x-auto rounded-[8px] border border-border">
      <table className="w-full min-w-[780px] border-collapse text-left text-xs">
        <caption className="border-b border-border bg-surface-subtle/50 px-3 py-2 text-left text-xs font-medium text-ink-muted">
          Daily analytics rollup in {tzLabel} ({currency}). Exact integer-paise figures matching the
          chart dataset; only dates with recorded non-test events are returned.
        </caption>
        <thead>
          <tr className="border-b border-border bg-surface-subtle/30 text-[11px] uppercase tracking-[0.04em] text-ink-muted">
            <th scope="col" className="px-3 py-2.5 font-semibold">
              Date ({tzLabel})
            </th>
            <th scope="col" className="px-3 py-2.5 text-right font-semibold">
              Net sales
            </th>
            <th scope="col" className="px-3 py-2.5 text-right font-semibold">
              Gross sales
            </th>
            <th scope="col" className="px-3 py-2.5 text-right font-semibold">
              Orders (prepaid / COD)
            </th>
            <th scope="col" className="px-3 py-2.5 text-right font-semibold">
              Product refunds
            </th>
            <th scope="col" className="px-3 py-2.5 text-right font-semibold">
              Prepaid captured
            </th>
            <th scope="col" className="px-3 py-2.5 text-right font-semibold">
              COD collected
            </th>
            <th scope="col" className="px-3 py-2.5 text-right font-semibold">
              Units / events
            </th>
          </tr>
        </thead>
        <tbody>
          {dailyTrend.map((point) => {
            const day = point.metricDay ?? "";
            return (
              <tr
                key={day}
                className="border-b border-border last:border-b-0 hover:bg-surface-subtle/40"
              >
                <th scope="row" className="whitespace-nowrap px-3 py-2.5 font-medium text-ink">
                  <span className="font-mono">{day}</span>
                  <span className="ml-1.5 text-[11px] font-normal text-ink-muted">
                    ({formatAnalyticsDayLabel(day)})
                  </span>
                </th>
                <td className="whitespace-nowrap px-3 py-2.5 text-right font-mono font-semibold tabular-nums text-ink">
                  {formatAnalyticsMoney(point.netSalesPaise, currency)}
                </td>
                <td className="whitespace-nowrap px-3 py-2.5 text-right font-mono tabular-nums text-ink">
                  {formatAnalyticsMoney(point.grossSalesPaise, currency)}
                </td>
                <td className="whitespace-nowrap px-3 py-2.5 text-right font-mono tabular-nums text-ink">
                  {point.eligibleOrderCount ?? 0} ({point.prepaidOrderCount ?? 0} /{" "}
                  {point.codOrderCount ?? 0})
                </td>
                <td className="whitespace-nowrap px-3 py-2.5 text-right font-mono tabular-nums text-ink">
                  {formatAnalyticsMoney(point.recognizedProductRefundPaise, currency)}
                </td>
                <td className="whitespace-nowrap px-3 py-2.5 text-right font-mono tabular-nums text-ink">
                  {formatAnalyticsMoney(point.capturedPaymentPaise, currency)}
                </td>
                <td className="whitespace-nowrap px-3 py-2.5 text-right font-mono tabular-nums text-ink">
                  {formatAnalyticsMoney(point.codCollectedPaise, currency)}
                </td>
                <td className="whitespace-nowrap px-3 py-2.5 text-right font-mono tabular-nums text-ink-muted">
                  {point.unitsSold ?? 0} / {point.sourceEventCount ?? 0}
                </td>
              </tr>
            );
          })}
        </tbody>
      </table>
    </div>
  );
}
