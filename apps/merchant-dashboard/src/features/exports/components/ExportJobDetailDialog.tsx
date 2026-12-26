import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Download } from "lucide-react";
import { Alert, Button, Dialog } from "@commerceos/ui";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { getMerchantErrorMessage } from "../../../lib/api/errors";
import { merchantQueryKeys } from "../../../lib/query/query-keys";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import { getExportJob } from "../api/exports-api";
import {
  EXPORT_POLL_INTERVAL_MS,
  EXPORT_SIGNED_URL_TTL_MINUTES,
  formatExportBytes,
  formatExportFilterSummary,
  formatExportTimestamp,
  formatExportTypeLabel,
  isExportArtifactDownloadable,
  isNonTerminalExportStatus,
} from "../exports-format";
import { useExportDownload } from "../useExportDownload";
import { ExportStatusBadge } from "./ExportStatusBadge";

export function ExportJobDetailDialog({
  exportId,
  onClose,
}: {
  readonly exportId: string | null;
  readonly onClose: () => void;
}) {
  const queryClient = useQueryClient();
  const { apiClient } = useMerchantRuntime();
  const { activeTenantId } = useMerchantWorkspace();
  const tenantId = activeTenantId ?? "";

  const detailQuery = useQuery({
    queryKey: [...merchantQueryKeys.tenant(tenantId).exports(), "detail", exportId] as const,
    queryFn: ({ signal }) => getExportJob(apiClient, exportId!, signal),
    enabled: Boolean(exportId && tenantId),
    retry: false,
    refetchInterval: (query) => {
      if (query.state.status === "error") return false;
      return isNonTerminalExportStatus(query.state.data?.status) ? EXPORT_POLL_INTERVAL_MS : false;
    },
  });

  const download = useExportDownload({
    timezone: detailQuery.data?.filters?.timezone,
    onArtifactStateChanged: () => {
      void queryClient.invalidateQueries({
        queryKey: merchantQueryKeys.tenant(tenantId).exports(),
      });
    },
  });

  if (!exportId) return null;

  const job = detailQuery.data;
  const canDownload = isExportArtifactDownloadable(job);
  const isDownloading = Boolean(job?.id && download.downloadingIds.has(job.id));

  return (
    <Dialog
      open={Boolean(exportId)}
      onClose={onClose}
      title={`Export job ${exportId.slice(0, 8)}`}
      description="Authoritative asynchronous export lifecycle metadata. Internal storage object keys and worker claim tokens are intentionally withheld."
      footer={
        <>
          <Button
            variant="outline"
            loading={detailQuery.isFetching}
            onClick={() => void detailQuery.refetch()}
          >
            Refresh status
          </Button>
          {canDownload && job?.id ? (
            <Button
              variant="primary"
              loading={isDownloading}
              onClick={() =>
                void download.requestDownload(
                  job.id!,
                  job.fileName ?? formatExportTypeLabel(job.type),
                  job.filters?.timezone,
                )
              }
            >
              <Download className="h-4 w-4" aria-hidden="true" />
              Download CSV
            </Button>
          ) : null}
          <Button variant={canDownload ? "outline" : "primary"} onClick={onClose}>
            Close
          </Button>
        </>
      }
    >
      {detailQuery.isError ? (
        <Alert tone="danger" title="Could not load export job">
          {getMerchantErrorMessage(detailQuery.error)}
        </Alert>
      ) : !job ? (
        <p className="py-4 text-sm text-ink-muted">Loading export job status…</p>
      ) : (
        <div className="space-y-4">
          <div className="flex flex-wrap items-center gap-2">
            <ExportStatusBadge status={job.status} />
            <span className="text-sm font-semibold text-ink">
              {formatExportTypeLabel(job.type)}
            </span>
            {isNonTerminalExportStatus(job.status) ? (
              <span className="text-xs text-ink-muted">
                · Polling every {EXPORT_POLL_INTERVAL_MS / 1000}s until terminal state
              </span>
            ) : null}
          </div>

          {download.feedback && download.feedback.exportId === job.id ? (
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

          {job.status === "RETRY_PENDING" ? (
            <Alert tone="warning" title="Temporary retry scheduled">
              The worker encountered a transient issue and queued an automatic retry with backoff.
              {job.safeError ? ` Last error: ${job.safeError}` : ""}
            </Alert>
          ) : job.status === "FAILED" ? (
            <Alert tone="danger" title="Export failed">
              {job.safeError ?? "Processing failed after maximum retry attempts."}
            </Alert>
          ) : canDownload ? (
            <Alert tone="success" title="Artifact ready for authorized download">
              CSV generation completed cleanly and the file is stored privately. Downloading
              requires FINANCE_EXPORT and fresh step-up MFA. Issued signed URLs expire in{" "}
              {EXPORT_SIGNED_URL_TTL_MINUTES} minutes (capped by artifact expiry) and cannot be
              revoked early after issuance.
            </Alert>
          ) : job.status === "READY" ? (
            <Alert tone="warning" title="Artifact no longer available">
              This job completed earlier, but the private artifact has expired or was cleaned up and
              cannot be downloaded.
            </Alert>
          ) : job.status === "EXPIRED" ? (
            <Alert tone="info" title="Artifact expired">
              This export passed its retention window and is no longer downloadable. Historical job
              metadata remains preserved.
            </Alert>
          ) : null}

          <dl className="grid grid-cols-1 gap-3 text-xs sm:grid-cols-2">
            <DetailRow label="Job ID" value={job.id ?? exportId} mono />
            <DetailRow label="Filters" value={formatExportFilterSummary(job)} />
            <DetailRow label="Attempts" value={String(job.attemptCount ?? 0)} mono />
            <DetailRow label="File name" value={job.fileName ?? "—"} mono />
            <DetailRow
              label="Rows / size"
              value={`${job.rowCount ?? "—"} rows · ${formatExportBytes(job.fileSizeBytes)}`}
              mono
            />
            <DetailRow
              label="Snapshot time"
              value={formatExportTimestamp(job.snapshotAt, job.filters?.timezone)}
            />
            <DetailRow
              label="Requested"
              value={formatExportTimestamp(job.requestedAt, job.filters?.timezone)}
            />
            <DetailRow
              label="Completed"
              value={formatExportTimestamp(job.completedAt, job.filters?.timezone)}
            />
            <DetailRow
              label="Expires"
              value={formatExportTimestamp(job.expiresAt, job.filters?.timezone)}
            />
            <DetailRow
              label="SHA-256 checksum"
              value={job.checksumSha256 ? `${job.checksumSha256.slice(0, 16)}…` : "—"}
              mono
            />
          </dl>
        </div>
      )}
    </Dialog>
  );
}

function DetailRow({
  label,
  value,
  mono = false,
}: {
  readonly label: string;
  readonly value: string;
  readonly mono?: boolean;
}) {
  return (
    <div className="rounded-[6px] border border-border bg-surface-subtle/40 px-2.5 py-2">
      <dt className="text-ink-muted">{label}</dt>
      <dd className={`mt-0.5 break-all text-ink ${mono ? "font-mono" : "font-medium"}`}>{value}</dd>
    </div>
  );
}
