import { useCallback, useRef, useState } from "react";
import type { MerchantExportDownloadResponse } from "@commerceos/api-client";
import { useMerchantRuntime } from "../../app/providers/MerchantRuntimeContext";
import { getMerchantErrorMessage, isMerchantApiError } from "../../lib/api/errors";
import { useStepUp } from "../mfa/StepUpContext";
import { createPermissionEvaluator } from "../permissions/permissions";
import { useMerchantWorkspace } from "../workspace/WorkspaceContext";
import { getExportDownload } from "./api/exports-api";
import {
  formatExportTimestamp,
  getSafeExportDownloadHref,
  isExportArtifactUnavailableError,
  isUncertainExportFailure,
  triggerSecureAttachmentDownload,
} from "./exports-format";

export interface ExportDownloadFeedback {
  readonly tenantId: string;
  readonly tone: "success" | "warning" | "danger";
  readonly exportId: string;
  readonly title: string;
  readonly message: string;
}

function resolveAllowLoopbackHttp(isProduction: boolean): boolean {
  if (!isProduction) return true;
  if (typeof window === "undefined") return false;
  return window.location.hostname === "localhost" || window.location.hostname === "127.0.0.1";
}

function describeStepUpFailure(reason: string): string {
  switch (reason) {
    case "CANCELLED":
      return "Identity verification cancelled — no download was initiated.";
    case "WORKSPACE_CHANGED":
      return "Workspace changed during verification — download request cancelled.";
    case "LOGGED_OUT":
      return "Session ended during verification — sign in again to download.";
    case "PERMISSION_REVOKED":
      return "FINANCE_EXPORT permission is no longer available for this workspace.";
    default:
      return "Identity verification could not be completed. No download was initiated.";
  }
}

export function useExportDownload({
  timezone,
  onArtifactStateChanged,
}: {
  readonly timezone?: string;
  readonly onArtifactStateChanged: () => void;
}) {
  const { apiClient, config } = useMerchantRuntime();
  const {
    activeTenantId,
    activeWorkspace,
    status: workspaceStatus,
    captureRequestScope,
    isScopeCurrent,
    beginPendingMutation,
  } = useMerchantWorkspace();
  const { requestStepUp } = useStepUp();

  const [downloadingIds, setDownloadingIds] = useState<ReadonlySet<string>>(() => new Set());
  const [feedback, setFeedback] = useState<ExportDownloadFeedback | null>(null);
  const inFlightIds = useRef<Set<string>>(new Set());

  const clearFeedback = useCallback(() => setFeedback(null), []);

  const requestDownload = useCallback(
    async (exportId: string, displayLabel?: string, jobTimezone?: string) => {
      if (!exportId || inFlightIds.current.has(exportId) || !activeTenantId) return;

      const evaluator = createPermissionEvaluator(activeWorkspace, workspaceStatus === "ready");
      if (!evaluator.hasPermission("FINANCE_EXPORT")) {
        setFeedback({
          tenantId: activeTenantId,
          tone: "danger",
          exportId,
          title: "Permission required",
          message: "FINANCE_EXPORT permission is required to download private CSV exports.",
        });
        return;
      }

      const scope = captureRequestScope();
      const release = beginPendingMutation(activeTenantId);
      inFlightIds.current.add(exportId);
      setDownloadingIds((prev) => {
        const next = new Set(prev);
        next.add(exportId);
        return next;
      });
      setFeedback(null);

      try {
        let auth: MerchantExportDownloadResponse;
        try {
          auth = await getExportDownload(apiClient, exportId);
        } catch (firstErr) {
          if (!isScopeCurrent(scope)) return;
          if (isMerchantApiError(firstErr) && firstErr.code === "MFA_STEP_UP_REQUIRED") {
            const outcome = await requestStepUp({
              reason: "Confirm your identity to download a private CSV export.",
              requiredPermission: "FINANCE_EXPORT",
              forceFresh: true,
            });
            if (!isScopeCurrent(scope)) return;
            if (!outcome.ok) {
              setFeedback({
                tenantId: activeTenantId,
                tone: outcome.reason === "CANCELLED" ? "warning" : "danger",
                exportId,
                title: "Download not authorized",
                message: describeStepUpFailure(outcome.reason),
              });
              return;
            }
            const freshEvaluator = createPermissionEvaluator(
              activeWorkspace,
              workspaceStatus === "ready",
            );
            if (!freshEvaluator.hasPermission("FINANCE_EXPORT")) {
              setFeedback({
                tenantId: activeTenantId,
                tone: "danger",
                exportId,
                title: "Permission required",
                message: "FINANCE_EXPORT permission is no longer granted for this workspace.",
              });
              return;
            }
            auth = await getExportDownload(apiClient, exportId);
          } else {
            throw firstErr;
          }
        }

        if (!isScopeCurrent(scope)) return;

        if (auth.downloadUrlExpiresAt) {
          const urlExpiryMs = Date.parse(auth.downloadUrlExpiresAt);
          if (!Number.isNaN(urlExpiryMs) && urlExpiryMs <= Date.now()) {
            onArtifactStateChanged();
            setFeedback({
              tenantId: activeTenantId,
              tone: "danger",
              exportId,
              title: "Download link expired",
              message:
                "The temporary download link expired before opening. Refresh job status and try again if the artifact is still retained.",
            });
            return;
          }
        }

        const safeHref = getSafeExportDownloadHref(
          auth.downloadUrl,
          resolveAllowLoopbackHttp(config.isProduction),
        );
        if (!safeHref) {
          setFeedback({
            tenantId: activeTenantId,
            tone: "danger",
            exportId,
            title: "Download blocked",
            message: "The server did not return an approved, credential-free storage download URL.",
          });
          return;
        }

        // Initiate browser attachment download immediately without storing the signed bearer URL
        // in React state, TanStack Query cache, route params, or Web Storage.
        triggerSecureAttachmentDownload(safeHref, auth.fileName);

        const tz = jobTimezone ?? timezone;
        const expirySuffix = auth.downloadUrlExpiresAt
          ? ` Link expires at ${formatExportTimestamp(auth.downloadUrlExpiresAt, tz)} and cannot be revoked early.`
          : " Short-lived signed link cannot be revoked early.";
        setFeedback({
          tenantId: activeTenantId,
          tone: "success",
          exportId,
          title: "Download initiated",
          message: `Authorized download initiated for ${auth.fileName ?? displayLabel ?? exportId.slice(0, 8)}.${expirySuffix}`,
        });
      } catch (caught) {
        if (!isScopeCurrent(scope)) return;
        if (isMerchantApiError(caught)) {
          if (isUncertainExportFailure(caught)) {
            setFeedback({
              tenantId: activeTenantId,
              tone: "warning",
              exportId,
              title: "Download response interrupted",
              message:
                "The download authorization response could not be confirmed. Refresh job status before retrying — no automatic retry loop was started.",
            });
            return;
          }
          if (isExportArtifactUnavailableError(caught) || caught.status === 403) {
            onArtifactStateChanged();
          }
        }
        setFeedback({
          tenantId: activeTenantId,
          tone: "danger",
          exportId,
          title: "Download unavailable",
          message: getMerchantErrorMessage(caught),
        });
      } finally {
        release();
        inFlightIds.current.delete(exportId);
        setDownloadingIds((prev) => {
          if (!prev.has(exportId)) return prev;
          const next = new Set(prev);
          next.delete(exportId);
          return next;
        });
      }
    },
    [
      activeTenantId,
      activeWorkspace,
      apiClient,
      beginPendingMutation,
      captureRequestScope,
      config.isProduction,
      isScopeCurrent,
      onArtifactStateChanged,
      requestStepUp,
      timezone,
      workspaceStatus,
    ],
  );

  const scopedFeedback = feedback && feedback.tenantId === activeTenantId ? feedback : null;

  return {
    downloadingIds,
    feedback: scopedFeedback,
    clearFeedback,
    requestDownload,
  };
}
