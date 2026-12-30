import { useState } from "react";
import { ExternalLink, Eye } from "lucide-react";
import type { IssuedPreviewTokenResponse } from "@commerceos/api-client";
import { Alert, Button } from "@commerceos/ui";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { getMerchantErrorMessage } from "../../../lib/api/errors";
import { formatIstTimestamp } from "../../staff/validation/staff-validation";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import { issueStorefrontPreviewToken } from "../api/preview-api";

export interface SignedPreviewActionProps {
  readonly target: "THEME" | "PAGE";
  readonly pageSlug?: string;
  readonly isDirty: boolean;
  readonly disabled?: boolean;
}

/**
 * Issues a short-lived signed draft preview URL from the backend for the currently SAVED revision.
 * Explicitly informs the merchant when unsaved local edits are excluded from preview.
 */
export function SignedPreviewAction({
  target,
  pageSlug,
  isDirty,
  disabled = false,
}: SignedPreviewActionProps) {
  const { apiClient } = useMerchantRuntime();
  const { captureRequestScope, isScopeCurrent } = useMerchantWorkspace();
  const [issuing, setIssuing] = useState(false);
  const [issued, setIssued] = useState<IssuedPreviewTokenResponse | null>(null);
  const [error, setError] = useState<string | null>(null);

  async function handleGenerate() {
    if (issuing || disabled) return;
    const scope = captureRequestScope();
    setIssuing(true);
    setError(null);
    try {
      const response = await issueStorefrontPreviewToken(apiClient, {
        target,
        ...(target === "PAGE" && pageSlug ? { pageSlug } : {}),
      });
      if (!isScopeCurrent(scope)) return;
      setIssued(response);
    } catch (err) {
      if (!isScopeCurrent(scope)) return;
      setIssued(null);
      setError(getMerchantErrorMessage(err));
    } finally {
      if (isScopeCurrent(scope)) setIssuing(false);
    }
  }

  return (
    <div className="space-y-2.5">
      <div className="flex flex-wrap items-center gap-2">
        <Button
          variant="outline"
          size="sm"
          disabled={disabled || issuing}
          onClick={() => void handleGenerate()}
        >
          <Eye className="h-3.5 w-3.5" aria-hidden="true" />
          {issuing
            ? "Generating preview…"
            : issued
              ? "Regenerate signed preview"
              : "Open signed preview"}
        </Button>
        {issued?.previewUrl ? (
          <a
            href={issued.previewUrl}
            target="_blank"
            rel="noopener noreferrer"
            className="inline-flex min-h-9 items-center gap-1.5 rounded-[6px] border border-accent bg-accent px-3 text-xs font-medium text-on-accent hover:opacity-90 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
          >
            <ExternalLink className="h-3.5 w-3.5" aria-hidden="true" />
            Launch preview tab
          </a>
        ) : null}
      </div>

      {isDirty ? (
        <p className="text-[11px] text-ink-muted">
          You have unsaved edits. Signed preview renders the last <strong>saved</strong> server
          draft — save first to include local changes.
        </p>
      ) : null}

      {error ? (
        <Alert tone="danger" title="Could not generate signed preview">
          <p>{error}</p>
        </Alert>
      ) : null}

      {issued ? (
        <Alert tone="info" title="Signed preview ready">
          <p className="text-xs">
            Bound to saved {issued.themeKind} theme rev (v{issued.themeVersion})
            {issued.pageSlug ? ` and /${issued.pageSlug} (${issued.pageKind})` : ""}. Expires{" "}
            {issued.expiresAt ? formatIstTimestamp(issued.expiresAt) : "in 15 minutes"}. Multi-read
            read-only link; regenerate if the draft changes.
          </p>
        </Alert>
      ) : null}
    </div>
  );
}
