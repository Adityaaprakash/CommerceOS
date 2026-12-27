import { useEffect, useState } from "react";
import { Link, useNavigate } from "react-router";
import type { AcceptInvitationResult } from "@commerceos/api-client";
import { Alert, Button, Field, Input } from "@commerceos/ui";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { MERCHANT_PUBLIC_ROUTES } from "../../../app/routing/routes";
import { getMerchantErrorMessage } from "../../../lib/api/errors";
import { AuthLayout } from "../../auth/AuthLayout";
import { useMerchantAuth } from "../../auth/MerchantAuthContext";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import { acceptStaffInvitation } from "../api/staff-api";
import { formatRoleLabel } from "../validation/staff-validation";

/**
 * Strips the single-use invitation token out of the URL immediately on mount before rendering,
 * preventing leakage into browser history, analytics, or referrers.
 */
export function AcceptInvitationPage() {
  const { apiClient } = useMerchantRuntime();
  const { refreshSession } = useMerchantAuth();
  const { refreshWorkspaces } = useMerchantWorkspace();
  const navigate = useNavigate();

  const [token, setToken] = useState<string>(() => {
    if (typeof window === "undefined") return "";
    const params = new URLSearchParams(window.location.search);
    return params.get("token")?.trim() ?? "";
  });
  const [submitting, setSubmitting] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [accepted, setAccepted] = useState<AcceptInvitationResult | null>(null);

  useEffect(() => {
    if (typeof window !== "undefined" && window.location.search.includes("token=")) {
      window.history.replaceState({}, document.title, window.location.pathname);
    }
  }, []);

  async function handleAccept(event: React.FormEvent) {
    event.preventDefault();
    const trimmed = token.trim();
    if (!trimmed) {
      setError("Paste the invitation token from your invitation link.");
      return;
    }
    setError(null);
    setSubmitting(true);
    try {
      const result = await acceptStaffInvitation(apiClient, trimmed);
      setToken("");
      setAccepted(result);
      await refreshWorkspaces();
      if (result.mfaEnrollmentRequired) {
        await refreshSession();
      }
    } catch (err) {
      setError(getMerchantErrorMessage(err));
    } finally {
      setSubmitting(false);
    }
  }

  return (
    <AuthLayout
      title="Accept staff invitation"
      description="Join the invited merchant workspace using your verified merchant account."
    >
      {accepted ? (
        <div className="space-y-4">
          <Alert tone="success" title="Invitation accepted">
            You joined the workspace as <strong>{formatRoleLabel(accepted.systemRole)}</strong>.
            {accepted.mfaEnrollmentRequired
              ? " Multi-factor authentication enrollment is required before opening this workspace."
              : " You can now open the workspace."}
          </Alert>
          {accepted.mfaEnrollmentRequired ? (
            <Button
              variant="primary"
              className="w-full"
              onClick={() => navigate(MERCHANT_PUBLIC_ROUTES.mfaEnroll, { replace: true })}
            >
              Set up authenticator MFA
            </Button>
          ) : (
            <Button
              variant="primary"
              className="w-full"
              onClick={() => navigate("/", { replace: true })}
            >
              Open workspace
            </Button>
          )}
        </div>
      ) : (
        <form onSubmit={(event) => void handleAccept(event)} noValidate className="space-y-4">
          {error ? (
            <Alert tone="danger" title="Could not accept invitation">
              {error}
            </Alert>
          ) : null}

          <Field
            label="Invitation token"
            id="accept-invitation-token"
            required
            description="Single-use token stripped from the URL automatically. Must match your verified email address."
          >
            <Input
              type="password"
              value={token}
              onChange={(e) => {
                setToken(e.target.value);
                setError(null);
              }}
              maxLength={512}
              autoComplete="off"
              spellCheck={false}
              className="font-mono"
            />
          </Field>

          <Button type="submit" variant="primary" className="w-full" loading={submitting}>
            Accept invitation
          </Button>
          <p className="text-center text-xs text-ink-muted">
            <Link to="/" className="underline hover:text-ink">
              Back to workspace
            </Link>
          </p>
        </form>
      )}
    </AuthLayout>
  );
}
