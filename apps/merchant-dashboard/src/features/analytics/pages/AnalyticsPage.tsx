import { useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Link } from "react-router";
import { Download, FileSpreadsheet, RefreshCw } from "lucide-react";
import type { MerchantExportJobResponse } from "@commerceos/api-client";
import { Alert, Badge, Button, ErrorState } from "@commerceos/ui";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { AppLoadingState } from "../../../components/feedback/FoundationStates";
import { PageHeader } from "../../../components/layout/PagePrimitives";
import { getMerchantErrorMessage } from "../../../lib/api/errors";
import { merchantQueryKeys } from "../../../lib/query/query-keys";
import { ExportRequestDialog } from "../../exports/components/ExportRequestDialog";
import { formatExportTypeLabel } from "../../exports/exports-format";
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
import { AnalyticsMetricDefinitions } from "../components/AnalyticsMetricDefinitions";
import { AnalyticsTrendsSection } from "../components/AnalyticsTrendsSection";

export function AnalyticsPage() {
  const queryClient = useQueryClient();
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
  const [exportDialogOpen, setExportDialogOpen] = useState(false);
  const [exportBanner, setExportBanner] = useState<{
    readonly tenantId: string;
    readonly title: string;
    readonly message: string;
  } | null>(null);
  const scopedExportBanner =
    exportBanner && exportBanner.tenantId === tenantId ? exportBanner : null;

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
              <>
                {data ? (
                  <Button variant="primary" onClick={() => setExportDialogOpen(true)}>
                    <FileSpreadsheet className="h-4 w-4" aria-hidden="true" />
                    Export SALES CSV
                  </Button>
                ) : null}
                <Button asChild variant="outline">
                  <Link to="/exports">
                    <Download className="h-4 w-4" aria-hidden="true" />
                    Exports
                  </Link>
                </Button>
              </>
            ) : null}
          </div>
        }
      />

      {scopedExportBanner ? (
        <Alert
          tone="success"
          title={scopedExportBanner.title}
          action={
            <div className="flex items-center gap-2">
              <Button asChild variant="outline" size="sm">
                <Link to="/exports">Open Exports</Link>
              </Button>
              <Button variant="ghost" size="sm" onClick={() => setExportBanner(null)}>
                Dismiss
              </Button>
            </div>
          }
        >
          {scopedExportBanner.message}
        </Alert>
      ) : null}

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
          <AnalyticsTrendsSection data={data} timezone={timezone} />
          <AnalyticsMetricDefinitions
            formula={data.netSalesFormula}
            timezone={timezone}
            definitionVersion={data.definitionVersion}
          />
        </div>
      ) : null}

      {exportDialogOpen && canExport ? (
        <ExportRequestDialog
          open={exportDialogOpen}
          initialType="SALES"
          initialStartDate={appliedRange.startDate}
          initialEndDate={appliedRange.endDate}
          initialTimezone={timezone}
          onClose={() => setExportDialogOpen(false)}
          onCreated={(job: MerchantExportJobResponse) => {
            void queryClient.invalidateQueries({
              queryKey: merchantQueryKeys.tenant(tenantId).exports(),
            });
            setExportBanner({
              tenantId,
              title: "Export job queued",
              message: `${formatExportTypeLabel(job.type)} export (${job.id?.slice(0, 8) ?? "job"}) was queued asynchronously for ${appliedRange.startDate} to ${appliedRange.endDate} (${timezone}). Open Exports to track completion and authorize download once READY.`,
            });
          }}
          onRefreshRequested={() =>
            void queryClient.invalidateQueries({
              queryKey: merchantQueryKeys.tenant(tenantId).exports(),
            })
          }
        />
      ) : null}
    </div>
  );
}
