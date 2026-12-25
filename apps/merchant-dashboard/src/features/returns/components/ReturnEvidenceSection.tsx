import * as React from "react";
import { useQueryClient } from "@tanstack/react-query";
import { Download, Eye, ShieldAlert, Upload, X } from "lucide-react";
import type { ReturnEvidenceView } from "@commerceos/api-client";
import { Alert, Button } from "@commerceos/ui";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { SurfaceCard } from "../../../components/layout/PagePrimitives";
import { getMerchantErrorMessage } from "../../../lib/api/errors";
import { merchantQueryKeys } from "../../../lib/query/query-keys";
import { PermissionGate } from "../../permissions/PermissionGuards";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import {
  completeReturnEvidenceUpload,
  getReturnEvidenceDownloadUrl,
  initiateReturnEvidenceUpload,
  uploadReturnEvidenceToStorage,
} from "../api/returns-api";
import {
  formatEvidenceBytes,
  formatReturnTimestamp,
  formatShortId,
  getSafeEvidenceDownloadHref,
  isPreviewableImageEvidence,
  validateReturnEvidenceFile,
} from "../returns-format";
import { EvidenceScanStatusBadge } from "./ReturnStatusBadges";

export function ReturnEvidenceSection({
  tenantId,
  returnRequestId,
  returnStatus,
  evidence,
}: {
  readonly tenantId: string;
  readonly returnRequestId: string;
  readonly returnStatus: string | undefined;
  readonly evidence: readonly ReturnEvidenceView[];
}) {
  const { apiClient, config } = useMerchantRuntime();
  const { captureRequestScope, isScopeCurrent, beginPendingMutation } = useMerchantWorkspace();
  const queryClient = useQueryClient();

  const fileInputRef = React.useRef<HTMLInputElement | null>(null);
  const [busyId, setBusyId] = React.useState<string | null>(null);
  const [previewState, setPreviewState] = React.useState<{
    readonly evidenceId: string;
    readonly url: string;
    readonly contentType: string;
  } | null>(null);
  const [uploading, setUploading] = React.useState(false);
  const [uploadNotice, setUploadNotice] = React.useState<{
    readonly tone: "info" | "danger";
    readonly title: string;
    readonly message: string;
  } | null>(null);
  const [downloadError, setDownloadError] = React.useState<string | null>(null);

  const allowLoopbackHttp = React.useMemo(() => {
    const isLoopbackOrigin =
      typeof window !== "undefined" &&
      (window.location.hostname === "localhost" || window.location.hostname === "127.0.0.1");
    return !config.isProduction || isLoopbackOrigin;
  }, [config.isProduction]);

  async function resolveFreshUrl(evidenceId: string): Promise<string | null> {
    setBusyId(evidenceId);
    setDownloadError(null);
    try {
      const fresh = await getReturnEvidenceDownloadUrl(apiClient, evidenceId);
      const href = getSafeEvidenceDownloadHref(fresh.url, allowLoopbackHttp);
      if (!href) {
        setDownloadError(
          "A valid short-lived signed URL could not be resolved for this evidence item.",
        );
        return null;
      }
      return href;
    } catch (caught) {
      setDownloadError(getMerchantErrorMessage(caught));
      return null;
    } finally {
      setBusyId(null);
    }
  }

  async function handleOpenSignedUrl(evidenceId: string) {
    if (busyId) return;
    const href = await resolveFreshUrl(evidenceId);
    if (href) {
      // Open short-lived signed URL in new tab without saving in Web Storage.
      window.open(href, "_blank", "noopener,noreferrer");
    }
  }

  async function handleTogglePreview(item: ReturnEvidenceView) {
    if (!item.id || busyId) return;
    if (previewState?.evidenceId === item.id) {
      setPreviewState(null);
      return;
    }
    const href = await resolveFreshUrl(item.id);
    if (href) {
      setPreviewState({
        evidenceId: item.id,
        url: href,
        contentType: item.contentType ?? "image/png",
      });
    }
  }

  async function handleMerchantFileUpload(event: React.ChangeEvent<HTMLInputElement>) {
    const file = event.target.files?.[0];
    event.target.value = "";
    if (!file || uploading) return;

    const checked = validateReturnEvidenceFile(file);
    if (!checked.ok) {
      setUploadNotice({
        tone: "danger",
        title: "Evidence file rejected",
        message: checked.message,
      });
      return;
    }

    const scope = captureRequestScope();
    const release = beginPendingMutation(tenantId);
    setUploading(true);
    setUploadNotice(null);

    try {
      const init = await initiateReturnEvidenceUpload(apiClient, returnRequestId, {
        contentType: checked.contentType,
        sizeBytes: file.size,
      });
      if (!init.evidenceId) {
        throw new Error("Server did not return an evidence identifier.");
      }
      await uploadReturnEvidenceToStorage(init, file);
      await completeReturnEvidenceUpload(apiClient, init.evidenceId);
      if (!isScopeCurrent(scope)) return;
      await Promise.all([
        queryClient.invalidateQueries({
          queryKey: merchantQueryKeys.tenant(tenantId).returnDetail(returnRequestId),
        }),
        queryClient.invalidateQueries({ queryKey: merchantQueryKeys.tenant(tenantId).returns() }),
      ]);
      setUploadNotice({
        tone: "info",
        title: "Evidence scanned and approved",
        message: `${file.name} passed malware scanning and signature checks and is now available via short-lived signed URLs.`,
      });
    } catch (caught) {
      if (isScopeCurrent(scope)) {
        await queryClient.invalidateQueries({
          queryKey: merchantQueryKeys.tenant(tenantId).returnDetail(returnRequestId),
        });
        setUploadNotice({
          tone: "danger",
          title: "Evidence upload or security scan rejected",
          message:
            caught instanceof Error && caught.name === "PresignedUploadError"
              ? caught.message
              : getMerchantErrorMessage(caught),
        });
      }
    } finally {
      release();
      setUploading(false);
    }
  }

  const uploadAllowedStatus =
    returnStatus !== "REJECTED" && returnStatus !== "WITHDRAWN" && returnStatus !== "RESOLVED";

  return (
    <SurfaceCard
      title="Return & inspection evidence"
      description="Private quarantine-to-media files scanned by ClamAV 1.5.5 and magic-byte verification. Only APPROVED evidence can be previewed or opened via 5-minute signed URLs."
      headerAction={
        uploadAllowedStatus ? (
          <PermissionGate anyOf={["ORDER_VIEW"]}>
            <div>
              <input
                ref={fileInputRef}
                type="file"
                accept=".jpg,.jpeg,.png,.pdf,image/jpeg,image/png,application/pdf"
                aria-label="Upload merchant inspection evidence"
                onChange={(e) => void handleMerchantFileUpload(e)}
                className="sr-only"
              />
              <Button
                variant="outline"
                size="sm"
                loading={uploading}
                onClick={() => fileInputRef.current?.click()}
              >
                <Upload className="h-4 w-4" aria-hidden="true" />
                Upload evidence
              </Button>
            </div>
          </PermissionGate>
        ) : undefined
      }
    >
      <div className="space-y-4">
        {uploadNotice ? (
          <Alert tone={uploadNotice.tone} title={uploadNotice.title}>
            {uploadNotice.message}
          </Alert>
        ) : null}

        {downloadError ? (
          <Alert tone="danger" title="Evidence download unavailable">
            {downloadError}
          </Alert>
        ) : null}

        {evidence.length === 0 ? (
          <p className="text-sm text-ink-muted">
            No shopper or merchant evidence files have been attached to this return yet.
          </p>
        ) : (
          <ul className="space-y-3">
            {evidence.map((item) => {
              const isApproved = item.status === "APPROVED" && Boolean(item.downloadable);
              const isPendingScan = item.status === "PENDING_SCAN";
              const isRejected = item.status === "REJECTED";
              const canPreviewImage = isApproved && isPreviewableImageEvidence(item.contentType);
              const isPreviewOpen = previewState?.evidenceId === item.id;

              return (
                <li
                  key={item.id}
                  className="space-y-3 rounded-[8px] border border-border bg-surface-subtle/40 p-4"
                >
                  <div className="flex flex-wrap items-center justify-between gap-2">
                    <div className="flex flex-wrap items-center gap-2">
                      <span className="font-mono text-xs font-semibold text-ink">
                        {formatShortId(item.id)}
                      </span>
                      <EvidenceScanStatusBadge status={item.status} />
                      <span className="font-mono text-xs text-ink-muted">
                        {item.contentType ?? "unknown"} · {formatEvidenceBytes(item.sizeBytes)}
                      </span>
                    </div>
                    <span className="text-xs text-ink-muted">
                      Uploaded {formatReturnTimestamp(item.createdAt)}
                    </span>
                  </div>

                  {isPendingScan ? (
                    <Alert tone="warning" title="Security scan pending">
                      ClamAV and binary signature validation have not completed yet. This file is
                      held in quarantine and cannot be downloaded or rendered.
                    </Alert>
                  ) : isRejected ? (
                    <div className="flex items-start gap-2 rounded-[6px] border border-danger/30 bg-danger/5 p-3 text-xs text-ink">
                      <ShieldAlert
                        className="mt-0.5 h-4 w-4 shrink-0 text-danger"
                        aria-hidden="true"
                      />
                      <span>
                        Rejected by security validation or malware scan. Quarantine object removed;
                        download and preview are permanently disabled.
                      </span>
                    </div>
                  ) : isApproved ? (
                    <PermissionGate
                      anyOf={["ORDER_VIEW"]}
                      fallback={
                        <p className="text-xs text-ink-muted">
                          Approved evidence is hidden from fulfilment-only roles; viewing or
                          downloading signed evidence requires ORDER_VIEW permission.
                        </p>
                      }
                    >
                      <div className="flex flex-wrap items-center gap-2">
                        {canPreviewImage && item.id ? (
                          <Button
                            size="sm"
                            variant="outline"
                            loading={busyId === item.id}
                            onClick={() => void handleTogglePreview(item)}
                          >
                            {isPreviewOpen ? (
                              <>
                                <X className="h-3.5 w-3.5" aria-hidden="true" />
                                Close preview
                              </>
                            ) : (
                              <>
                                <Eye className="h-3.5 w-3.5" aria-hidden="true" />
                                Preview image
                              </>
                            )}
                          </Button>
                        ) : null}
                        {item.id ? (
                          <Button
                            size="sm"
                            variant="outline"
                            loading={busyId === item.id}
                            onClick={() => void handleOpenSignedUrl(item.id!)}
                          >
                            <Download className="h-3.5 w-3.5" aria-hidden="true" />
                            Open signed file
                          </Button>
                        ) : null}
                        <span className="text-xs text-ink-muted">
                          Short-lived 5-minute signed URL
                        </span>
                      </div>
                    </PermissionGate>
                  ) : null}

                  {isPreviewOpen && previewState ? (
                    <div className="space-y-2 rounded-[6px] border border-border bg-surface p-3">
                      <p className="text-xs text-ink-muted">
                        Clean scanned preview ({previewState.contentType}) rendered from short-lived
                        signed object URL.
                      </p>
                      <img
                        src={previewState.url}
                        alt={`Approved return evidence ${formatShortId(item.id)}`}
                        className="max-h-80 w-auto max-w-full rounded-[4px] border border-border object-contain"
                      />
                    </div>
                  ) : null}
                </li>
              );
            })}
          </ul>
        )}
      </div>
    </SurfaceCard>
  );
}
