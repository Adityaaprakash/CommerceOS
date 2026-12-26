import type { AnalyticsDailyPoint } from "@commerceos/api-client";
import {
  Bar,
  BarChart,
  CartesianGrid,
  ReferenceLine,
  ResponsiveContainer,
  Tooltip,
  XAxis,
  YAxis,
} from "recharts";
import {
  formatAnalyticsDayLabel,
  formatAnalyticsMoney,
  getTimezoneShortLabel,
  type TrendSeriesOption,
} from "../analytics-format";
import type { AnalyticsTimezoneValue } from "../api/analytics-api";

function formatAxisTick(value: number, unit: "INR" | "COUNT", currency: string): string {
  if (unit === "COUNT") {
    return String(Math.round(value));
  }
  const absRupees = Math.abs(value) / 100;
  if (absRupees >= 100_000) {
    const sign = value < 0 ? "-" : "";
    return `${sign}₹${(absRupees / 100_000).toFixed(1)}L`;
  }
  if (absRupees >= 1_000) {
    const sign = value < 0 ? "-" : "";
    return `${sign}₹${(absRupees / 1_000).toFixed(1)}k`;
  }
  return formatAnalyticsMoney(Math.round(value), currency);
}

export function AnalyticsTrendChart({
  dailyTrend,
  series,
  timezone,
  currency,
}: {
  readonly dailyTrend: readonly AnalyticsDailyPoint[];
  readonly series: TrendSeriesOption;
  readonly timezone: AnalyticsTimezoneValue;
  readonly currency: string;
}) {
  const tzLabel = getTimezoneShortLabel(timezone);
  const chartData = dailyTrend.map((point) => ({
    metricDay: point.metricDay ?? "",
    dayLabel: formatAnalyticsDayLabel(point.metricDay ?? ""),
    value: Number(point[series.key] ?? 0),
  }));

  const hasNegative = chartData.some((d) => d.value < 0);
  const totalValue = chartData.reduce((acc, row) => acc + row.value, 0);
  const totalFormatted =
    series.unit === "INR"
      ? formatAnalyticsMoney(totalValue, currency)
      : `${totalValue} order${totalValue === 1 ? "" : "s"}`;

  return (
    <div className="space-y-3">
      <div className="flex flex-wrap items-center justify-between gap-2 text-xs text-ink-muted">
        <div className="flex items-center gap-2">
          <span
            aria-hidden="true"
            className="inline-block h-2.5 w-2.5 rounded-[2px]"
            style={{ backgroundColor: series.color }}
          />
          <span className="font-medium text-ink">
            {series.label} ({series.unit === "INR" ? currency : "count"})
          </span>
          <span>· {tzLabel}</span>
        </div>
        <span className="font-mono tabular-nums text-ink">
          Returned-days total: <strong>{totalFormatted}</strong>
        </span>
      </div>

      <div
        role="img"
        aria-label={`${series.label} daily bar chart in ${tzLabel} covering ${chartData.length} recorded day(s); total ${totalFormatted}. Switch to Table view for full row-by-row values.`}
        className="h-[280px] w-full min-w-0"
      >
        <ResponsiveContainer width="100%" height="100%">
          <BarChart data={chartData} margin={{ top: 10, right: 16, left: 8, bottom: 8 }}>
            <CartesianGrid strokeDasharray="3 3" stroke="#e4e4e7" vertical={false} />
            <XAxis
              dataKey="dayLabel"
              tick={{ fill: "#52525b", fontSize: 12 }}
              axisLine={{ stroke: "#d4d4d8" }}
              tickLine={false}
            />
            <YAxis
              width={72}
              tick={{ fill: "#52525b", fontSize: 12 }}
              axisLine={false}
              tickLine={false}
              allowDecimals={false}
              tickFormatter={(v) => formatAxisTick(Number(v), series.unit, currency)}
            />
            <Tooltip
              cursor={{ fill: "rgba(24, 24, 27, 0.05)" }}
              formatter={(value) => {
                const numeric = Number(value ?? 0);
                return [
                  series.unit === "INR"
                    ? formatAnalyticsMoney(numeric, currency)
                    : `${numeric} order${numeric === 1 ? "" : "s"}`,
                  series.label,
                ];
              }}
              labelFormatter={(_label, payload) => {
                const row = payload?.[0]?.payload as { metricDay?: string } | undefined;
                return row?.metricDay ? `${row.metricDay} (${tzLabel})` : String(_label ?? "");
              }}
              contentStyle={{
                backgroundColor: "#ffffff",
                borderColor: "#d4d4d8",
                borderRadius: "8px",
                fontSize: "12px",
                color: "#18181b",
              }}
            />
            {hasNegative ? <ReferenceLine y={0} stroke="#71717a" /> : null}
            <Bar
              dataKey="value"
              name={series.label}
              fill={series.color}
              radius={[4, 4, 0, 0]}
              maxBarSize={48}
              isAnimationActive={false}
            />
          </BarChart>
        </ResponsiveContainer>
      </div>

      <p className="text-[11px] text-ink-subtle">
        {series.description} Only dates with recorded non-test events are returned by the backend;
        missing calendar days are not fabricated. Select <strong>Table</strong> above for exact
        keyboard- and screen-reader-accessible daily figures.
      </p>
    </div>
  );
}
