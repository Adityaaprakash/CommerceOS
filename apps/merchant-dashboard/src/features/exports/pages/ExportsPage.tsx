import { useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Download, Plus, RefreshCw } from "lucide-react";
import { Link } from "react-router";
import type { MerchantExportJobResponse } from "@commerceos/api-client";
import { Alert, Button, EmptyState, ErrorState, Select } from "@commerceos/ui";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { PageHeader, SurfaceCard } from "../../../components/layout/PagePrimitives";
import {
  DataTableContainer,
  DataTableHeaderCell,
  DataTableLoadingRows,
} from "../../../components/tables/DataTable";
import { getMerchantErrorMessage, isMerchantApiError } from "../../../lib/api/errors";
import { merchantQueryKeys } from "../../../lib/query/query-keys";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import {
  type ExportJobStatusValue,
  type ExportJobTypeValue,
  listExportJobs,
} from "../api/exports-api";
import {
  EXPORT_ARTIFACT_TTL_HOURS,
  EXPORT_PAGE_SIZE_OPTIONS,
  EXPORT_POLL_INTERVAL_MS,
  EXPORT_SIGNED_URL_TTL_MINUTES,
  EXPORT_STATUS_OPTIONS,
  EXPORT_TYPE_OPTIONS,
  formatExportBytes,
  formatExportFilterSummary,
  formatExportTimestamp,
  formatExportTypeLabel,
  hasNonTerminalExportJobs,
  isExportArtifactDownloadable,
  isNonTerminalExportStatus,
} from "../exports-format";
import { ExportJobDetailDialog } from "../components/ExportJobDetailDialog";
import { ExportRequestDialog } from "../components/ExportRequestDialog";
import { ExportStatusBadge } from "../components/ExportStatusBadge";
import { useExportDownload } from "../useExportDownload";

export function ExportsPage() {
  const queryClient = useQueryClient();
  const { apiClient } = useMerchantRuntime();
  const { activeTenantId, activeWorkspace } = useMerchantWorkspace();
  const tenantId = activeTenantId ?? "";

  const [typeFilter, setTypeFilter] = useState<ExportJobTypeValue | "">("");
  const [statusFilter, setStatusFilter] = useState<ExportJobStatusValue | "">("");
  const [pageSize, setPageSize] = useState<number>(20);
  const scopeKey = `${tenantId}|${typeFilter}|${statusFilter}|${pageSize}`;
  const [pagination, setPagination] = useState<{
    readonly scopeKey: string;
    readonly cursorStack: readonly (string | undefined)[];
  }>({ scopeKey, cursorStack: [undefined] });
  const cursorStack = pagination.scopeKey === scopeKey ? pagination.cursorStack : [undefined];
  const currentCursor = cursorStack[cursorStack.length - 1];

  const [requestOpen, setRequestOpen] = useState(false);
  const [selectedJobId, setSelectedJobId] = useState<string | null>(null);
  const [banner, setBanner] = useState<{
    readonly tenantId: string;
    readonly tone: "success" | "info";
    readonly title: string;
    readonly message: string;
  } | null>(null);

  const download = useExportDownload({
    onArtifactStateChanged: () => {
      void queryClient.invalidateQueries({
        queryKey: merchantQueryKeys.tenant(tenantId).exports(),
      });
    },
  });
  const scopedBanner = banner && banner.tenantId === tenantId ? banner : null;

  const exportsQuery = useQuery({
    queryKey: [
      ...merchantQueryKeys.tenant(tenantId).exports(),
      typeFilter,
      statusFilter,
      pageSize,
      currentCursor ?? "FIRST",
    ] as const,
    queryFn: ({ signal }) =>
      listExportJobs(
        apiClient,
        {
          ...(typeFilter ? { type: typeFilter } : {}),
          ...(statusFilter ? { status: statusFilter } : {}),
          ...(currentCursor ? { cursor: currentCursor } : {}),
          limit: pageSize,
        },
        signal,
      ),
    enabled: Boolean(tenantId),
    retry: false,
    refetchInterval: (query) => {
      if (query.state.status === "error") return false;
      return hasNonTerminalExportJobs(query.state.data?.items) ? EXPORT_POLL_INTERVAL_MS : false;
    },
  });

  const items = exportsQuery.data?.items ?? [];
  const activePolling = hasNonTerminalExportJobs(items) && exportsQuery.status !== "error";
  const invalidCursor =
    exportsQuery.isError &&
    isMerchantApiError(exportsQuery.error) &&
    (exportsQuery.error.kind === "VALIDATION" ||
      exportsQuery.error.code === "INVALID_CURSOR" ||
      exportsQuery.error.violations.some((v) => v.pointer.toLowerCase().includes("cursor")));

  function handleCreated(job: MerchantExportJobResponse) {
    void queryClient.invalidateQueries({ queryKey: merchantQueryKeys.tenant(tenantId).exports() });
    setPagination({ scopeKey, cursorStack: [undefined] });
    setBanner({
      tenantId,
      tone: "success",
      title: "Export job queued",
      message: `${formatExportTypeLabel(job.type)} export (${job.id?.slice(0, 8) ?? "job"}) queued cleanly. Status updates automatically until READY.`,
    });
  }

  return (
    <div className="space-y-6">
      <PageHeader
        title="Exports"
        description={`Asynchronous formula-safe CSV export jobs (SALES, INVENTORY, TAX) for ${activeWorkspace?.name ?? "the active workspace"}.`}
        breadcrumbs={[
          { label: "Overview", to: "/" },
          { label: "Analytics", to: "/analytics" },
          { label: "Exports" },
        ]}
        actions={
          <div className="flex flex-wrap items-center gap-2">
            <Button asChild variant="outline">
              <Link to="/analytics">Analytics</Link>
            </Button>
            <Button
              variant="outline"
              loading={exportsQuery.isFetching}
              onClick={() => void exportsQuery.refetch()}
            >
              <RefreshCw className="h-4 w-4" aria-hidden="true" />
              Refresh
            </Button>
            <Button variant="primary" onClick={() => setRequestOpen(true)}>
              <Plus className="h-4 w-4" aria-hidden="true" />
              New export
            </Button>
          </div>
        }
      />

      {scopedBanner ? (
        <Alert
          tone={scopedBanner.tone}
          title={scopedBanner.title}
          action={
            <Button variant="ghost" size="sm" onClick={() => setBanner(null)}>
              Dismiss
            </Button>
          }
        >
          {scopedBanner.message}
        </Alert>
      ) : null}

      {download.feedback ? (
        <Alert
          tone={download.feedback.tone}
          title={download.feedback.title}
          action={
            <Button variant="ghost" size="sm" onClick={download.clearFeedback}>
              Dismiss
            </Button>
          }
        >
          {download.feedback.message}
        </Alert>
      ) : null}

      <Alert tone="info" title="Private artifact lifecycle">
        Exports run asynchronously on isolated worker nodes and produce formula-safe UTF-8 CSVs
        stored privately for {EXPORT_ARTIFACT_TTL_HOURS} hours. Each download requires{" "}
        <code>FINANCE_EXPORT</code> and fresh step-up MFA, issuing a signed link capped at{" "}
        {EXPORT_SIGNED_URL_TTL_MINUTES} minutes (never longer than artifact expiry). Issued links
        are short-lived bearer credentials and cannot be revoked early.
      </Alert>

      {activePolling ? (
        <p className="text-xs font-medium text-ink-muted" aria-live="polite">
          Auto-refresh active ({EXPORT_POLL_INTERVAL_MS / 1000}s interval) while queued/processing
          jobs complete. Polling stops automatically at terminal states.
        </p>
      ) : null}

      <SurfaceCard
        title="Export job history"
        description="Immutable audit record of requested CSV exports. Progress percentages are not invented; non-terminal jobs display live worker state."
      >
        {exportsQuery.isError ? (
          invalidCursor ? (
            <ErrorState
              title="Pagination cursor expired"
              description="The saved cursor no longer matches the active workspace or filters."
              action={
                <Button
                  variant="outline"
                  onClick={() => setPagination({ scopeKey, cursorStack: [undefined] })}
                >
                  Reset to first page
                </Button>
              }
            />
          ) : (
            <ErrorState
              title="Unable to load export jobs"
              description={getMerchantErrorMessage(exportsQuery.error)}
              action={
                <Button variant="outline" onClick={() => void exportsQuery.refetch()}>
                  Retry
                </Button>
              }
            />
          )
        ) : (
          <DataTableContainer
            caption={`CSV export jobs for ${activeWorkspace?.name ?? "active workspace"}`}
            toolbar={
              <div className="flex flex-wrap items-center gap-2 border-b border-border px-4 py-3">
                <Select
                  aria-label="Filter by export category"
                  className="w-full sm:w-52"
                  value={typeFilter}
                  onChange={(e) => {
                    const next = e.target.value as ExportJobTypeValue | "";
                    setTypeFilter(next);
                    setPagination({
                      scopeKey: `${tenantId}|${next}|${statusFilter}|${pageSize}`,
                      cursorStack: [undefined],
                    });
                  }}
                >
                  <option value="">All categories</option>
                  {EXPORT_TYPE_OPTIONS.map((opt) => (
                    <option key={opt.value} value={opt.value}>
                      {formatExportTypeLabel(opt.value)}
                    </option>
                  ))}
                </Select>
                <Select
                  aria-label="Filter by export status"
                  className="w-full sm:w-44"
                  value={statusFilter}
                  onChange={(e) => {
                    const next = e.target.value as ExportJobStatusValue | "";
                    setStatusFilter(next);
                    setPagination({
                      scopeKey: `${tenantId}|${typeFilter}|${next}|${pageSize}`,
                      cursorStack: [undefined],
                    });
                  }}
                >
                  <option value="">All statuses</option>
                  {EXPORT_STATUS_OPTIONS.map((opt) => (
                    <option key={opt.value} value={opt.value}>
                      {opt.label}
                    </option>
                  ))}
                </Select>
                <Select
                  aria-label="Exports per page"
                  className="w-full sm:w-32"
                  value={String(pageSize)}
                  onChange={(e) => {
                    const next = Number.parseInt(e.target.value, 10) || 20;
                    setPageSize(next);
                    setPagination({
                      scopeKey: `${tenantId}|${typeFilter}|${statusFilter}|${next}`,
                      cursorStack: [undefined],
                    });
                  }}
                >
                  {EXPORT_PAGE_SIZE_OPTIONS.map((sz) => (
                    <option key={sz} value={sz}>
                      {sz} / page
                    </option>
                  ))}
                </Select>
              </div>
            }
            pagination={
              items.length > 0 || cursorStack.length > 1
                ? {
                    hasPrevious: cursorStack.length > 1 && !exportsQuery.isFetching,
                    hasNext: Boolean(exportsQuery.data?.hasMore) && !exportsQuery.isFetching,
                    onPrevious: () =>
                      setPagination({
                        scopeKey,
                        cursorStack:
                          cursorStack.length > 1 ? cursorStack.slice(0, -1) : [undefined],
                      }),
                    onNext: () => {
                      if (exportsQuery.data?.nextCursor) {
                        setPagination({
                          scopeKey,
                          cursorStack: [...cursorStack, exportsQuery.data.nextCursor],
                        });
                      }
                    },
                    pageLabel: `Page ${cursorStack.length} (${items.length} loaded)`,
                  }
                : undefined
            }
          >
            <thead>
              <tr>
                <DataTableHeaderCell className="px-3">Category &amp; ref</DataTableHeaderCell>
                <DataTableHeaderCell className="px-3">Filters</DataTableHeaderCell>
                <DataTableHeaderCell className="px-3">Status</DataTableHeaderCell>
                <DataTableHeaderCell className="px-3">Rows / size</DataTableHeaderCell>
                <DataTableHeaderCell className="px-3">Requested / expires</DataTableHeaderCell>
                <DataTableHeaderCell align="right" className="px-3">
                  Actions
                </DataTableHeaderCell>
              </tr>
            </thead>
            {exportsQuery.isLoading || (exportsQuery.isFetching && items.length === 0) ? (
              <DataTableLoadingRows columns={6} rows={3} />
            ) : items.length === 0 ? (
              <tbody>
                <tr>
                  <td colSpan={6} className="px-4 py-10">
                    <EmptyState
                      title={
                        typeFilter || statusFilter
                          ? "No matching export jobs"
                          : "No exports requested yet"
                      }
                      description={
                        typeFilter || statusFilter
                          ? "Adjust or clear filters to inspect other export jobs."
                          : "Queue a SALES, INVENTORY, or TAX CSV export to generate a formula-safe private artifact."
                      }
                      action={
                        <Button variant="primary" onClick={() => setRequestOpen(true)}>
                          New export
                        </Button>
                      }
                    />
                  </td>
                </tr>
              </tbody>
            ) : (
              <tbody>
                {items.map((job) => (
                  <tr
                    key={job.id}
                    className="border-b border-border last:border-b-0 hover:bg-surface-subtle/60"
                  >
                    <td className="px-3 py-3 text-sm align-top">
                      <p className="font-semibold text-ink">{formatExportTypeLabel(job.type)}</p>
                      <p className="font-mono text-[11px] text-ink-muted">
                        {job.id?.slice(0, 8) ?? "—"}
                      </p>
                    </td>
                    <td className="px-3 py-3 text-xs text-ink-muted align-top">
                      {formatExportFilterSummary(job)}
                    </td>
                    <td className="px-3 py-3 text-xs align-top">
                      <div className="space-y-1">
                        <ExportStatusBadge status={job.status} />
                        {isNonTerminalExportStatus(job.status) ? (
                          <p className="text-[11px] text-ink-muted">
                            Attempt {job.attemptCount ?? 0} · In progress
                          </p>
                        ) : job.status === "FAILED" && job.safeError ? (
                          <p className="max-w-[200px] truncate text-[11px] text-danger">
                            {job.safeError}
                          </p>
                        ) : job.status === "READY" && isExportArtifactDownloadable(job) ? (
                          <p className="text-[11px] text-ink-muted">Private artifact ready</p>
                        ) : job.status === "READY" ? (
                          <p className="text-[11px] text-ink-muted">Artifact unavailable</p>
                        ) : job.status === "EXPIRED" ? (
                          <p className="text-[11px] text-ink-muted">Expired (no download)</p>
                        ) : null}
                      </div>
                    </td>
                    <td className="whitespace-nowrap px-3 py-3 text-xs font-mono tabular-nums text-ink align-top">
                      {job.status === "READY" || job.status === "EXPIRED" ? (
                        <>
                          <p>{job.rowCount ?? 0} rows</p>
                          <p className="text-ink-muted">{formatExportBytes(job.fileSizeBytes)}</p>
                        </>
                      ) : (
                        <span className="text-ink-muted">—</span>
                      )}
                    </td>
                    <td className="whitespace-nowrap px-3 py-3 text-xs text-ink-muted align-top">
                      <p>{formatExportTimestamp(job.requestedAt, job.filters?.timezone)}</p>
                      {job.expiresAt ? (
                        <p className="text-[11px]">
                          Exp: {formatExportTimestamp(job.expiresAt, job.filters?.timezone)}
                        </p>
                      ) : null}
                    </td>
                    <td className="whitespace-nowrap px-3 py-3 text-right align-top">
                      <div className="flex flex-wrap items-center justify-end gap-2">
                        {isExportArtifactDownloadable(job) && job.id ? (
                          <Button
                            variant="primary"
                            size="sm"
                            loading={download.downloadingIds.has(job.id)}
                            aria-label={`Download CSV for ${formatExportTypeLabel(job.type)} export ${job.id.slice(0, 8)}`}
                            onClick={() =>
                              void download.requestDownload(
                                job.id!,
                                job.fileName ?? formatExportTypeLabel(job.type),
                                job.filters?.timezone,
                              )
                            }
                          >
                            <Download className="h-3.5 w-3.5" aria-hidden="true" />
                            Download CSV
                          </Button>
                        ) : null}
                        <Button
                          variant="outline"
                          size="sm"
                          aria-label={`Details for ${formatExportTypeLabel(job.type)} export ${job.id?.slice(0, 8) ?? ""}`}
                          onClick={() => setSelectedJobId(job.id ?? null)}
                        >
                          Details
                        </Button>
                      </div>
                    </td>
                  </tr>
                ))}
              </tbody>
            )}
          </DataTableContainer>
        )}
      </SurfaceCard>

      {requestOpen ? (
        <ExportRequestDialog
          open={requestOpen}
          onClose={() => setRequestOpen(false)}
          onCreated={handleCreated}
          onRefreshRequested={() =>
            void queryClient.invalidateQueries({
              queryKey: merchantQueryKeys.tenant(tenantId).exports(),
            })
          }
        />
      ) : null}

      <ExportJobDetailDialog exportId={selectedJobId} onClose={() => setSelectedJobId(null)} />
    </div>
  );
}
