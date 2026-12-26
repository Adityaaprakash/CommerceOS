import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { Link } from "react-router";
import { Download, RefreshCw } from "lucide-react";
import { Alert, Badge, Button, EmptyState, ErrorState } from "@commerceos/ui";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { AppLoadingState } from "../../../components/feedback/FoundationStates";
import { PageHeader, SurfaceCard } from "../../../components/layout/PagePrimitives";
import { getMerchantErrorMessage } from "../../../lib/api/errors";
import { merchantQueryKeys } from "../../../lib/query/query-keys";
import { createPermissionEvaluator } from "../../permissions/permissions";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import {
  ANALYTICS_DEFAULT_TIMEZONE,
  type AnalyticsDatePreset,
  countInclusiveDays,
  formatFreshnessTimestamp,
  resolvePresetRange,
  validateAnalyticsDateRange,
} from "../analytics-format";
import { type AnalyticsTimezoneValue, getMerchantAnalytics } from "../api/analytics-api";
import { AnalyticsFilters } from "../components/AnalyticsFilters";
import { AnalyticsKpiGrid } from "../components/AnalyticsKpiGrid";

export function AnalyticsPage() {
  const { apiClient } = useMerchantRuntime();
  const { activeTenantId, activeWorkspace, status: workspaceStatus } = useMerchantWorkspace();
  const tenantId = activeTenantId ?? "";

  const evaluator = createPermissionEvaluator(activeWorkspace, workspaceStatus === "ready");
  const canExport = evaluator.hasPermission("FINANCE_EXPORT");

  const [timezone, setTimezone] = useState<AnalyticsTimezoneValue>(ANALYTICS_DEFAULT_TIMEZONE);
  const [preset, setPreset] = useState<AnalyticsDatePreset>("LAST_30_DAYS");
  const [appliedRange, setAppliedRange] = useState(() =>
    resolvePresetRange("LAST_30_DAYS", ANALYTICS_DEFAULT_TIMEZONE),
  );
  const [draftStartDate, setDraftStartDate] = useState(appliedRange.startDate);
  const [draftEndDate, setDraftEndDate] = useState(appliedRange.endDate);
  const [validationError, setValidationError] = useState<string | null>(null);

  const analyticsQuery = useQuery({
    queryKey: [
      ...merchantQueryKeys.tenant(tenantId).analytics(),
      appliedRange.startDate,
      appliedRange.endDate,
      timezone,
    ] as const,
    queryFn: ({ signal }) =>
      getMerchantAnalytics(
        apiClient,
        {
          startDate: appliedRange.startDate,
          endDate: appliedRange.endDate,
          timezone,
          currency: "INR",
          metric: "ALL",
        },
        signal,
      ),
    enabled: Boolean(tenantId && canExport),
    retry: false,
  });

  function handlePresetSelect(nextPreset: Exclude<AnalyticsDatePreset, "CUSTOM">) {
    const range = resolvePresetRange(nextPreset, timezone);
    setPreset(nextPreset);
    setDraftStartDate(range.startDate);
    setDraftEndDate(range.endDate);
    setAppliedRange(range);
    setValidationError(null);
  }

  function handleTimezoneChange(nextTimezone: AnalyticsTimezoneValue) {
    setTimezone(nextTimezone);
    setValidationError(null);
    if (preset !== "CUSTOM") {
      const range = resolvePresetRange(preset, nextTimezone);
      setDraftStartDate(range.startDate);
      setDraftEndDate(range.endDate);
      setAppliedRange(range);
    }
  }

  function handleApplyCustomRange() {
    const check = validateAnalyticsDateRange(draftStartDate, draftEndDate);
    if (!check.ok) {
      setValidationError(check.error);
      return;
    }
    setValidationError(null);
    setPreset("CUSTOM");
    setAppliedRange({ startDate: draftStartDate, endDate: draftEndDate });
  }

  const data = analyticsQuery.data;
  const freshness = data?.freshness;
  const inclusiveDays = countInclusiveDays(appliedRange.startDate, appliedRange.endDate);
  const hasMaterializedBuckets = Boolean(data && (data.dailyTrend?.length ?? 0) > 0);

  return (
    <div className="space-y-6">
      <PageHeader
        title="Analytics"
        description={`Authoritative sales, order, and refund metrics for ${activeWorkspace?.name ?? "the active workspace"}.`}
        breadcrumbs={[{ label: "Overview", to: "/" }, { label: "Analytics" }]}
        actions={
          <div className="flex flex-wrap items-center gap-2">
            <Button
              variant="outline"
              loading={analyticsQuery.isFetching}
              onClick={() => void analyticsQuery.refetch()}
            >
              <RefreshCw className="h-4 w-4" aria-hidden="true" />
              Refresh
            </Button>
            {canExport ? (
              <Button asChild variant="outline">
                <Link to="/exports">
                  <Download className="h-4 w-4" aria-hidden="true" />
                  Exports
                </Link>
              </Button>
            ) : null}
          </div>
        }
      />

      <AnalyticsFilters
        preset={preset}
        draftStartDate={draftStartDate}
        draftEndDate={draftEndDate}
        timezone={timezone}
        validationError={validationError}
        loading={analyticsQuery.isFetching}
        onPresetSelect={handlePresetSelect}
        onDraftStartChange={setDraftStartDate}
        onDraftEndChange={setDraftEndDate}
        onTimezoneChange={handleTimezoneChange}
        onApplyCustomRange={handleApplyCustomRange}
      />

      {freshness ? (
        <div
          className="flex flex-wrap items-center gap-2 text-xs text-ink-muted"
          aria-live="polite"
        >
          <Badge tone={freshness.upToDate ? "success" : "warning"}>
            {freshness.upToDate
              ? "Rollup up to date"
              : `${freshness.pendingDirtyBuckets ?? 0} bucket(s) awaiting aggregation`}
          </Badge>
          <span>
            Last aggregated: {formatFreshnessTimestamp(freshness.lastAggregatedAt, timezone)}
          </span>
          <span>·</span>
          <span>
            Window: {inclusiveDays} day{inclusiveDays === 1 ? "" : "s"}
          </span>
        </div>
      ) : null}

      {freshness && !freshness.upToDate ? (
        <Alert tone="warning" title="Aggregation in progress">
          Late-arriving or newly recorded commerce events are queued for worker rollup. Metrics
          update automatically once dirty date buckets are processed.
        </Alert>
      ) : null}

      {analyticsQuery.isLoading ? (
        <AppLoadingState label="Loading authoritative analytics…" />
      ) : analyticsQuery.isError ? (
        <ErrorState
          title="Analytics unavailable"
          description={`Metrics could not be loaded from the backend. No placeholder zeros are shown. ${getMerchantErrorMessage(analyticsQuery.error)}`}
          action={
            <Button variant="outline" onClick={() => void analyticsQuery.refetch()}>
              Retry
            </Button>
          }
        />
      ) : data ? (
        <div className="space-y-6">
          <AnalyticsKpiGrid data={data} timezone={timezone} />

          {!hasMaterializedBuckets ? (
            <SurfaceCard title="No recorded activity in this window">
              <EmptyState
                title="No daily metrics for this period"
                description="No eligible non-test commerce orders, payments, or refunds were aggregated in the selected date range and timezone. Pending-payment and test orders are intentionally excluded."
              />
            </SurfaceCard>
          ) : null}
        </div>
      ) : null}
    </div>
  );
}
