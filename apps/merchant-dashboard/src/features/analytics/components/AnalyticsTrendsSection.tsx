import { useState } from "react";
import type { MerchantAnalyticsResponse } from "@commerceos/api-client";
import { BarChart3, Table2 } from "lucide-react";
import { Button, EmptyState } from "@commerceos/ui";
import { SurfaceCard } from "../../../components/layout/PagePrimitives";
import {
  getTimezoneShortLabel,
  TREND_SERIES_OPTIONS,
  type TrendSeriesKey,
} from "../analytics-format";
import type { AnalyticsTimezoneValue } from "../api/analytics-api";
import { AnalyticsTrendChart } from "./AnalyticsTrendChart";
import { AnalyticsTrendTable } from "./AnalyticsTrendTable";

export function AnalyticsTrendsSection({
  data,
  timezone,
}: {
  readonly data: MerchantAnalyticsResponse;
  readonly timezone: AnalyticsTimezoneValue;
}) {
  const [viewMode, setViewMode] = useState<"chart" | "table">("chart");
  const [selectedSeriesKey, setSelectedSeriesKey] = useState<TrendSeriesKey>("netSalesPaise");

  const dailyTrend = data.dailyTrend ?? [];
  const currency = data.currency ?? "INR";
  const tzLabel = getTimezoneShortLabel(timezone);
  const activeSeries =
    TREND_SERIES_OPTIONS.find((s) => s.key === selectedSeriesKey) ?? TREND_SERIES_OPTIONS[0]!;

  return (
    <SurfaceCard
      title={`Daily trends (${tzLabel})`}
      description="Separate single-scale series directly from materialized daily rollups. Toggle to Table for exact accessible figures."
      headerAction={
        <div
          className="inline-flex rounded-[6px] border border-border bg-surface-subtle p-0.5"
          role="group"
          aria-label="Trend presentation"
        >
          <Button
            type="button"
            size="sm"
            variant={viewMode === "chart" ? "primary" : "ghost"}
            aria-pressed={viewMode === "chart"}
            onClick={() => setViewMode("chart")}
          >
            <BarChart3 className="h-3.5 w-3.5" aria-hidden="true" />
            Chart
          </Button>
          <Button
            type="button"
            size="sm"
            variant={viewMode === "table" ? "primary" : "ghost"}
            aria-pressed={viewMode === "table"}
            onClick={() => setViewMode("table")}
          >
            <Table2 className="h-3.5 w-3.5" aria-hidden="true" />
            Table
          </Button>
        </div>
      }
    >
      {dailyTrend.length === 0 ? (
        <EmptyState
          title="No daily metrics for this period"
          description="No eligible non-test commerce orders, payments, or refunds were aggregated in the selected date range and timezone. Pending-payment and test orders are intentionally excluded."
        />
      ) : (
        <div className="space-y-4">
          {viewMode === "chart" ? (
            <>
              <div className="flex flex-wrap gap-1.5" role="group" aria-label="Select trend metric">
                {TREND_SERIES_OPTIONS.map((option) => (
                  <Button
                    key={option.key}
                    type="button"
                    size="sm"
                    variant={selectedSeriesKey === option.key ? "primary" : "outline"}
                    aria-pressed={selectedSeriesKey === option.key}
                    onClick={() => setSelectedSeriesKey(option.key)}
                  >
                    {option.label}
                  </Button>
                ))}
              </div>
              <AnalyticsTrendChart
                dailyTrend={dailyTrend}
                series={activeSeries}
                timezone={timezone}
                currency={currency}
              />
            </>
          ) : (
            <AnalyticsTrendTable dailyTrend={dailyTrend} timezone={timezone} currency={currency} />
          )}
        </div>
      )}
    </SurfaceCard>
  );
}
