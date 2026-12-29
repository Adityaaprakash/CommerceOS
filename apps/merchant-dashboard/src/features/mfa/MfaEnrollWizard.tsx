import { useEffect, useState } from "react";
import { zodResolver } from "@hookform/resolvers/zod";
import QRCode from "qrcode";
import { useForm } from "react-hook-form";
import { useNavigate, useSearchParams } from "react-router";
import { Check, Copy, Download, ShieldAlert, ShieldCheck } from "lucide-react";
import { Alert, Button, Checkbox, Field, Input } from "@commerceos/ui";
import { useMerchantRuntime } from "../../app/providers/MerchantRuntimeContext";
import { MERCHANT_PUBLIC_ROUTES } from "../../app/routing/routes";
import { getMerchantErrorMessage, isMerchantApiError } from "../../lib/api/errors";
import { AuthLayout } from "../auth/AuthLayout";
import { useMerchantAuth } from "../auth/MerchantAuthContext";
import {
  merchantTotpCodeSchema,
  sanitizeReturnPath,
  type MerchantTotpCodeInput,
} from "../auth/auth-validation";

type WizardStep = "intro" | "setup" | "verify" | "recovery" | "done";

/**
 * Mandatory 5-step TOTP MFA enrollment wizard backed by `/api/v1/auth/mfa/enroll` and
 * `/api/v1/auth/mfa/enroll/confirm`. Generates QR representations strictly locally in-browser
 * (never sends secrets to third-party QR services) and keeps secrets & recovery codes strictly in
 * transient component memory, clearing them immediately on completion or sign-out.
 */
export function MfaEnrollWizard() {
  const { apiClient, csrfManager } = useMerchantRuntime();
  const {
    status: authStatus,
    identity,
    refreshSession,
    logout,
    isSigningOut,
    logoutError,
  } = useMerchantAuth();
  const navigate = useNavigate();
  const [searchParams] = useSearchParams();
  const nextPath = sanitizeReturnPath(searchParams.get("next"), "/");

  const [step, setStep] = useState<WizardStep>("intro");
  const [starting, setStarting] = useState(false);
  const [serverError, setServerError] = useState<string | null>(null);
  const [manualSecret, setManualSecret] = useState<string | null>(null);
  const [issuer, setIssuer] = useState<string>("CommerceOS");
  const [qrDataUrl, setQrDataUrl] = useState<string | null>(null);
  const [expiresAt, setExpiresAt] = useState<string | null>(null);
  const [recoveryCodes, setRecoveryCodes] = useState<readonly string[]>([]);
  const [codesSavedConfirmed, setCodesSavedConfirmed] = useState(false);
  const [copiedSecret, setCopiedSecret] = useState(false);
  const [copiedCodes, setCopiedCodes] = useState(false);

  const form = useForm<MerchantTotpCodeInput>({
    resolver: zodResolver(merchantTotpCodeSchema),
    defaultValues: { code: "" },
  });

  // Clear all sensitive enrollment material if component unmounts or user logs out
  useEffect(() => {
    return () => {
      setManualSecret(null);
      setQrDataUrl(null);
      setRecoveryCodes([]);
    };
  }, []);

  const clearSecretsFromMemory = () => {
    setManualSecret(null);
    setQrDataUrl(null);
    setExpiresAt(null);
  };

  const handleStartEnrollment = async () => {
    setStarting(true);
    setServerError(null);
    try {
      const csrf = await csrfManager.ensureToken(async () => {
        const res = await apiClient.getCsrfToken();
        return res.csrfToken ?? null;
      });
      const res = await apiClient.enrollMfa(csrf);
      const secret = res.manualEntrySecret?.trim() ?? "";
      const uri = res.provisioningUri?.trim() ?? "";
      if (!secret || !uri) {
        setServerError("Server did not return authenticator setup data. Please retry.");
        return;
      }
      const dataUrl = await QRCode.toDataURL(uri, {
        errorCorrectionLevel: "M",
        width: 200,
        margin: 2,
      });
      setManualSecret(secret);
      setIssuer(res.issuer?.trim() || "CommerceOS");
      setExpiresAt(res.expiresAt ?? null);
      setQrDataUrl(dataUrl);
      setStep("setup");
    } catch (error) {
      if (isMerchantApiError(error) && error.kind === "CSRF_INVALID") {
        csrfManager.reset();
      }
      setServerError(getMerchantErrorMessage(error));
    } finally {
      setStarting(false);
    }
  };

  const handleCopyText = async (text: string, target: "secret" | "codes") => {
    try {
      await navigator.clipboard.writeText(text);
      if (target === "secret") {
        setCopiedSecret(true);
        setTimeout(() => setCopiedSecret(false), 2000);
      } else {
        setCopiedCodes(true);
        setTimeout(() => setCopiedCodes(false), 2000);
      }
    } catch {
      setServerError("Clipboard access was denied. Please copy the value manually.");
    }
  };

  const handleDownloadRecoveryCodes = () => {
    if (recoveryCodes.length === 0) return;
    const content = [
      "CommerceOS Merchant — Single-use MFA recovery codes",
      "Store these offline in a secure password manager or safe.",
      "",
      ...recoveryCodes,
      "",
    ].join("\n");
    const blob = new Blob([content], { type: "text/plain;charset=utf-8" });
    const url = URL.createObjectURL(blob);
    const a = document.createElement("a");
    a.href = url;
    a.download = "commerceos-recovery-codes.txt";
    a.click();
    URL.revokeObjectURL(url);
  };

  const handleConfirmTotp = form.handleSubmit(async (values) => {
    setServerError(null);
    try {
      const csrf = await csrfManager.ensureToken(async () => {
        const res = await apiClient.getCsrfToken();
        return res.csrfToken ?? null;
      });
      const res = await apiClient.confirmMfaEnrollment({ code: values.code.trim() }, csrf);
      if (res.csrfToken) {
        csrfManager.setToken(res.csrfToken);
      }
      clearSecretsFromMemory();
      form.reset({ code: "" });
      const codes = res.recoveryCodes ?? [];
      setRecoveryCodes(codes);
      setCodesSavedConfirmed(false);
      setStep(codes.length > 0 ? "recovery" : "done");
    } catch (error) {
      if (isMerchantApiError(error)) {
        if (error.kind === "CSRF_INVALID") {
          csrfManager.reset();
        }
        if (error.kind === "RATE_LIMITED") {
          setServerError(
            error.retryAfterSeconds
              ? `Too many attempts. Please wait ${error.retryAfterSeconds} seconds.`
              : "Too many attempts. Please wait before trying again.",
          );
          return;
        }
      }
      setServerError(getMerchantErrorMessage(error));
    }
  });

  const handleComplete = async () => {
    setRecoveryCodes([]);
    setCodesSavedConfirmed(false);
    setStep("done");
    await refreshSession();
    navigate(nextPath, { replace: true });
  };

  const handleSignOut = () => {
    clearSecretsFromMemory();
    setRecoveryCodes([]);
    void logout().then((res) => {
      if (res.ok) {
        navigate(MERCHANT_PUBLIC_ROUTES.login, { replace: true });
      }
    });
  };

  if (authStatus === "anonymous" || authStatus === "session_expired") {
    return (
      <AuthLayout title="Sign in required" description="Sign in to set up multi-factor security.">
        <Button
          className="min-h-11 w-full"
          onClick={() => navigate(MERCHANT_PUBLIC_ROUTES.login, { replace: true })}
        >
          Go to sign in
        </Button>
      </AuthLayout>
    );
  }

  return (
    <AuthLayout
      title={
        step === "intro"
          ? "Set up two-step verification"
          : step === "setup"
            ? "Scan authenticator QR code"
            : step === "verify"
              ? "Verify your authenticator"
              : step === "recovery"
                ? "Save your recovery codes"
                : "MFA enabled"
      }
      description={
        step === "intro"
          ? "Your merchant role requires multi-factor authentication before operational routes can open."
          : step === "setup"
            ? "Use an authenticator app (Google Authenticator, 1Password, Authy, etc.). QR generation runs locally in your browser."
            : step === "verify"
              ? "Enter the 6-digit code displayed in your authenticator app to confirm enrollment."
              : step === "recovery"
                ? "Each recovery code can be used once if you lose access to your authenticator. They are shown only once."
                : "Revalidating your authenticated merchant session…"
      }
    >
      <div className="space-y-4">
        {logoutError ? (
          <Alert tone="danger" title="Sign-out issue">
            {logoutError}
          </Alert>
        ) : null}

        {serverError ? (
          <Alert tone="danger" title="MFA setup notice">
            {serverError}
          </Alert>
        ) : null}

        {step === "intro" ? (
          <div className="space-y-4">
            <div className="flex items-start gap-2.5 rounded-[6px] border border-border bg-surface-subtle p-3 text-xs leading-relaxed text-ink-muted">
              <ShieldAlert className="mt-0.5 h-4 w-4 shrink-0 text-warning" aria-hidden="true" />
              <div>
                <p className="font-semibold text-ink">
                  {identity?.displayName || "Authenticated merchant"}
                </p>
                <p className="mt-0.5">
                  You will scan a locally generated QR code, confirm a 6-digit TOTP code, and save
                  single-use recovery codes before accessing the dashboard.
                </p>
              </div>
            </div>
            <Button
              className="min-h-11 w-full"
              loading={starting}
              onClick={() => void handleStartEnrollment()}
            >
              Start authenticator setup
            </Button>
          </div>
        ) : null}

        {step === "setup" ? (
          <div className="space-y-4">
            {qrDataUrl ? (
              <div className="flex flex-col items-center gap-2 rounded-[8px] border border-border bg-surface p-4">
                <img
                  src={qrDataUrl}
                  alt={`QR code for ${issuer} authenticator setup`}
                  width={200}
                  height={200}
                  className="h-[200px] w-[200px]"
                />
                <p className="text-[11px] text-ink-muted">
                  Issuer: <span className="font-medium text-ink">{issuer}</span>
                </p>
              </div>
            ) : null}

            {manualSecret ? (
              <div className="space-y-1.5 rounded-[6px] border border-border bg-surface-subtle p-3">
                <p className="text-[11px] font-semibold uppercase tracking-[0.05em] text-ink-muted">
                  Manual setup key
                </p>
                <div className="flex items-center justify-between gap-2">
                  <code className="min-w-0 break-all font-mono text-xs text-ink">
                    {manualSecret}
                  </code>
                  <Button
                    variant="outline"
                    size="sm"
                    onClick={() => void handleCopyText(manualSecret, "secret")}
                    aria-label="Copy manual setup key"
                  >
                    {copiedSecret ? (
                      <Check className="h-3.5 w-3.5" aria-hidden="true" />
                    ) : (
                      <Copy className="h-3.5 w-3.5" aria-hidden="true" />
                    )}
                    {copiedSecret ? "Copied" : "Copy"}
                  </Button>
                </div>
                {expiresAt ? (
                  <p className="text-[11px] text-ink-muted">
                    Setup window expires at {new Date(expiresAt).toLocaleTimeString()}.
                  </p>
                ) : null}
              </div>
            ) : null}

            <Button className="min-h-11 w-full" onClick={() => setStep("verify")}>
              I added it to my authenticator
            </Button>
          </div>
        ) : null}

        {step === "verify" ? (
          <form
            onSubmit={(event) => void handleConfirmTotp(event)}
            noValidate
            className="space-y-4"
          >
            <Field
              id="mfa-enroll-totp"
              label="6-digit verification code"
              description="Paste or enter the code generated by your authenticator app."
              error={form.formState.errors.code?.message}
            >
              <Input
                id="mfa-enroll-totp"
                type="text"
                inputMode="numeric"
                autoComplete="one-time-code"
                maxLength={6}
                invalid={Boolean(form.formState.errors.code)}
                className="min-h-11 font-mono tracking-[0.2em]"
                {...form.register("code")}
              />
            </Field>
            <Button type="submit" className="min-h-11 w-full" loading={form.formState.isSubmitting}>
              Confirm & enable MFA
            </Button>
            <Button
              type="button"
              variant="outline"
              className="min-h-10 w-full"
              onClick={() => setStep("setup")}
            >
              Back to QR code
            </Button>
          </form>
        ) : null}

        {step === "recovery" ? (
          <div className="space-y-4">
            <Alert tone="warning" title="Shown once only">
              These single-use codes are not stored in browser storage and cannot be viewed again
              after leaving this screen.
            </Alert>

            <div
              role="region"
              aria-label="Single-use MFA recovery codes"
              className="grid grid-cols-2 gap-2 rounded-[6px] border border-border bg-surface-subtle p-3 font-mono text-xs text-ink"
            >
              {recoveryCodes.map((code, idx) => (
                <span key={`${idx}-${code}`} className="select-all">
                  {code}
                </span>
              ))}
            </div>

            <div className="flex flex-wrap gap-2">
              <Button
                variant="outline"
                size="sm"
                className="flex-1"
                onClick={() => void handleCopyText(recoveryCodes.join("\n"), "codes")}
              >
                {copiedCodes ? (
                  <Check className="h-3.5 w-3.5" aria-hidden="true" />
                ) : (
                  <Copy className="h-3.5 w-3.5" aria-hidden="true" />
                )}
                {copiedCodes ? "Copied" : "Copy codes"}
              </Button>
              <Button
                variant="outline"
                size="sm"
                className="flex-1"
                onClick={handleDownloadRecoveryCodes}
              >
                <Download className="h-3.5 w-3.5" aria-hidden="true" />
                Download .txt
              </Button>
            </div>

            <Checkbox
              id="mfa-recovery-saved"
              label="I have saved these recovery codes in a secure location."
              checked={codesSavedConfirmed}
              onChange={(event) => setCodesSavedConfirmed(event.target.checked)}
            />

            <Button
              className="min-h-11 w-full"
              disabled={!codesSavedConfirmed}
              onClick={() => void handleComplete()}
            >
              <ShieldCheck className="h-4 w-4" aria-hidden="true" />
              Finish & open workspace
            </Button>
          </div>
        ) : null}

        {step === "done" ? (
          <div className="space-y-4">
            <Alert tone="success" title="Multi-factor authentication active">
              Your session has been verified with MFA.
            </Alert>
            <Button className="min-h-11 w-full" onClick={() => void handleComplete()}>
              Continue to workspace
            </Button>
          </div>
        ) : null}

        <div className="border-t border-border pt-3 text-center">
          <button
            type="button"
            disabled={isSigningOut}
            onClick={handleSignOut}
            className="text-xs font-medium text-ink-muted underline-offset-4 hover:text-ink hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus disabled:opacity-50"
          >
            {isSigningOut ? "Signing out…" : "Sign out"}
          </button>
        </div>
      </div>
    </AuthLayout>
  );
}
