import { useEffect, useState } from "react";
import { zodResolver } from "@hookform/resolvers/zod";
import { useForm } from "react-hook-form";
import { Link, Navigate, useLocation, useNavigate, useSearchParams } from "react-router";
import { ShieldAlert, ShieldCheck } from "lucide-react";
import { Alert, Button, Field, FieldError, FieldLabel, Input } from "@commerceos/ui";
import { MERCHANT_PUBLIC_ROUTES } from "../../app/routing/routes";
import { getMerchantErrorMessage, isMerchantApiError } from "../../lib/api/errors";
import { AuthLayout } from "./AuthLayout";
import { PasswordInput } from "./PasswordInput";
import { useMerchantAuth } from "./MerchantAuthContext";
import {
  MERCHANT_PASSWORD_MIN_LENGTH,
  merchantEmailActionSchema,
  merchantLoginSchema,
  merchantRecoveryCodeSchema,
  merchantResetPasswordSchema,
  merchantTotpCodeSchema,
  sanitizeReturnPath,
  type MerchantEmailActionInput,
  type MerchantLoginInput,
  type MerchantRecoveryCodeInput,
  type MerchantResetPasswordInput,
  type MerchantTotpCodeInput,
} from "./auth-validation";

function formatRateLimitDetail(error: unknown): string {
  if (isMerchantApiError(error) && error.kind === "RATE_LIMITED") {
    if (error.retryAfterSeconds && error.retryAfterSeconds > 0) {
      return `Too many attempts. Please wait ${error.retryAfterSeconds} seconds before trying again.`;
    }
    return "Too many attempts. Please wait before trying again.";
  }
  return getMerchantErrorMessage(error);
}

export function LoginPage() {
  const { login } = useMerchantAuth();
  const navigate = useNavigate();
  const [searchParams] = useSearchParams();
  const [serverError, setServerError] = useState<string | null>(null);
  const expired = searchParams.get("reason") === "expired";
  const nextPath = sanitizeReturnPath(searchParams.get("next"), "/");

  const {
    register,
    handleSubmit,
    setError,
    formState: { errors, isSubmitting },
  } = useForm<MerchantLoginInput>({
    resolver: zodResolver(merchantLoginSchema),
    defaultValues: { email: "", password: "" },
  });

  const onSubmit = handleSubmit(async (values) => {
    setServerError(null);
    try {
      const nextStatus = await login(values.email, values.password);
      if (nextStatus === "challenge_required") {
        navigate(MERCHANT_PUBLIC_ROUTES.challenge, { replace: true });
      } else if (nextStatus === "mfa_enrollment_required") {
        navigate(MERCHANT_PUBLIC_ROUTES.mfaEnroll, { replace: true });
      } else {
        navigate(nextPath, { replace: true });
      }
    } catch (error) {
      if (isMerchantApiError(error)) {
        if (error.fieldErrors.email) {
          setError("email", { message: error.fieldErrors.email });
        }
        if (error.fieldErrors.password) {
          setError("password", { message: error.fieldErrors.password });
        }
      }
      setServerError(formatRateLimitDetail(error));
    }
  });

  return (
    <AuthLayout
      title="Sign in"
      description="Access your CommerceOS merchant workspace."
      footer={
        <span>
          Merchant accounts are provisioned by workspace administrators. Self-registration is
          disabled in this portal.
        </span>
      }
    >
      <form onSubmit={(event) => void onSubmit(event)} noValidate className="space-y-4">
        {expired ? (
          <Alert tone="warning" title="Session expired">
            Your previous session ended. Sign in again to continue.
          </Alert>
        ) : null}

        {serverError ? (
          <Alert tone="danger" title="Sign-in failed">
            {serverError}
          </Alert>
        ) : null}

        <Field id="login-email" label="Work email" error={errors.email?.message}>
          <Input
            id="login-email"
            type="email"
            autoComplete="username"
            inputMode="email"
            invalid={Boolean(errors.email)}
            className="min-h-11"
            {...register("email")}
          />
        </Field>

        <div className="flex flex-col gap-1.5">
          <div className="flex items-center justify-between gap-2">
            <FieldLabel htmlFor="login-password">Password</FieldLabel>
            <Link
              to={MERCHANT_PUBLIC_ROUTES.forgotPassword}
              className="rounded-[2px] text-xs font-medium text-ink-muted underline-offset-4 hover:text-ink hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
            >
              Forgot password?
            </Link>
          </div>
          <PasswordInput
            id="login-password"
            autoComplete="current-password"
            invalid={Boolean(errors.password)}
            aria-invalid={Boolean(errors.password)}
            aria-describedby={errors.password ? "login-password-error" : undefined}
            {...register("password")}
          />
          {errors.password ? (
            <FieldError id="login-password-error">{errors.password.message}</FieldError>
          ) : null}
        </div>

        <Button type="submit" className="min-h-11 w-full" loading={isSubmitting}>
          Sign in
        </Button>

        <div className="border-t border-border pt-4 text-center text-xs text-ink-muted">
          Need to verify your email address?{" "}
          <Link
            to={MERCHANT_PUBLIC_ROUTES.verifyEmail}
            className="font-medium text-ink underline underline-offset-4 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
          >
            Verify email
          </Link>
        </div>
      </form>
    </AuthLayout>
  );
}

export function ForgotPasswordPage() {
  const { requestPasswordReset } = useMerchantAuth();
  const [serverError, setServerError] = useState<string | null>(null);
  const [submittedMessage, setSubmittedMessage] = useState<string | null>(null);

  const {
    register,
    handleSubmit,
    formState: { errors, isSubmitting },
  } = useForm<MerchantEmailActionInput>({
    resolver: zodResolver(merchantEmailActionSchema),
    defaultValues: { email: "" },
  });

  const onSubmit = handleSubmit(async (values) => {
    setServerError(null);
    setSubmittedMessage(null);
    try {
      const res = await requestPasswordReset(values.email);
      setSubmittedMessage(
        res.message ||
          "If an eligible merchant account exists for that email, a password reset link has been sent.",
      );
    } catch (error) {
      setServerError(formatRateLimitDetail(error));
    }
  });

  return (
    <AuthLayout
      title="Reset your password"
      description="Enter your merchant account email to request a single-use password reset link."
    >
      <form onSubmit={(event) => void onSubmit(event)} noValidate className="space-y-4">
        {submittedMessage ? (
          <Alert tone="success" title="Request accepted">
            {submittedMessage}
          </Alert>
        ) : null}

        {serverError ? (
          <Alert tone="danger" title="Request could not be sent">
            {serverError}
          </Alert>
        ) : null}

        <Field id="forgot-email" label="Work email" error={errors.email?.message}>
          <Input
            id="forgot-email"
            type="email"
            autoComplete="email"
            invalid={Boolean(errors.email)}
            className="min-h-11"
            {...register("email")}
          />
        </Field>

        <Button type="submit" className="min-h-11 w-full" loading={isSubmitting}>
          Send reset link
        </Button>

        <p className="text-center text-xs text-ink-muted">
          <Link
            to={MERCHANT_PUBLIC_ROUTES.login}
            className="font-medium text-ink underline underline-offset-4 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
          >
            Back to sign in
          </Link>
        </p>
      </form>
    </AuthLayout>
  );
}

export function ResetPasswordPage() {
  const { resetPassword } = useMerchantAuth();
  const location = useLocation();
  const [searchParams] = useSearchParams();
  const [resetToken] = useState(() => searchParams.get("token")?.trim() ?? "");
  const [serverError, setServerError] = useState<string | null>(null);
  const [completed, setCompleted] = useState(false);

  useEffect(() => {
    if (searchParams.has("token")) {
      window.history.replaceState({}, "", location.pathname);
    }
  }, [location.pathname, searchParams]);

  const {
    register,
    handleSubmit,
    setError,
    formState: { errors, isSubmitting },
  } = useForm<MerchantResetPasswordInput>({
    resolver: zodResolver(merchantResetPasswordSchema),
    defaultValues: { newPassword: "", confirmPassword: "" },
  });

  const onSubmit = handleSubmit(async (values) => {
    setServerError(null);
    if (!resetToken) {
      setServerError("Reset token is missing or invalid. Request a new password reset link.");
      return;
    }
    try {
      await resetPassword(resetToken, values.newPassword);
      setCompleted(true);
    } catch (error) {
      if (isMerchantApiError(error) && error.fieldErrors.newPassword) {
        setError("newPassword", { message: error.fieldErrors.newPassword });
      }
      setServerError(formatRateLimitDetail(error));
    }
  });

  return (
    <AuthLayout
      title="Choose a new password"
      description="Completing a password reset revokes all active merchant sessions."
    >
      {completed ? (
        <div className="space-y-4">
          <Alert tone="success" title="Password updated">
            Your password has been updated and prior sessions have been revoked. Sign in with your
            new password.
          </Alert>
          <Button asChild className="min-h-11 w-full">
            <Link to={MERCHANT_PUBLIC_ROUTES.login}>Continue to sign in</Link>
          </Button>
        </div>
      ) : !resetToken ? (
        <div className="space-y-4">
          <Alert tone="warning" title="Reset link incomplete">
            No reset token was found in the URL. Request a fresh password reset link to continue.
          </Alert>
          <Button asChild variant="outline" className="min-h-11 w-full">
            <Link to={MERCHANT_PUBLIC_ROUTES.forgotPassword}>Request new reset link</Link>
          </Button>
        </div>
      ) : (
        <form onSubmit={(event) => void onSubmit(event)} noValidate className="space-y-4">
          {serverError ? (
            <Alert tone="danger" title="Password reset failed">
              {serverError}
            </Alert>
          ) : null}

          <Field
            id="reset-new-password"
            label="New password"
            description={`Use at least ${MERCHANT_PASSWORD_MIN_LENGTH} characters (maximum 128). Paste and password managers are supported.`}
            error={errors.newPassword?.message}
          >
            <PasswordInput
              id="reset-new-password"
              autoComplete="new-password"
              invalid={Boolean(errors.newPassword)}
              {...register("newPassword")}
            />
          </Field>

          <Field
            id="reset-confirm-password"
            label="Confirm new password"
            error={errors.confirmPassword?.message}
          >
            <PasswordInput
              id="reset-confirm-password"
              autoComplete="new-password"
              invalid={Boolean(errors.confirmPassword)}
              {...register("confirmPassword")}
            />
          </Field>

          <Button type="submit" className="min-h-11 w-full" loading={isSubmitting}>
            Update password
          </Button>
        </form>
      )}
    </AuthLayout>
  );
}

export function VerifyEmailPage() {
  const { verifyEmail, resendVerification } = useMerchantAuth();
  const location = useLocation();
  const [searchParams] = useSearchParams();
  const [verifyToken] = useState(() => searchParams.get("token")?.trim() ?? "");
  const [verifyStatus, setVerifyStatus] = useState<"idle" | "verifying" | "success" | "error">(
    "idle",
  );
  const [verifyMessage, setVerifyMessage] = useState<string | null>(null);
  const [resendMessage, setResendMessage] = useState<string | null>(null);
  const [resendError, setResendError] = useState<string | null>(null);

  useEffect(() => {
    if (searchParams.has("token")) {
      window.history.replaceState({}, "", location.pathname);
    }
  }, [location.pathname, searchParams]);

  const {
    register,
    handleSubmit,
    formState: { errors, isSubmitting },
  } = useForm<MerchantEmailActionInput>({
    resolver: zodResolver(merchantEmailActionSchema),
    defaultValues: { email: "" },
  });

  const handleConfirmVerification = async () => {
    setVerifyStatus("verifying");
    setVerifyMessage(null);
    try {
      const res = await verifyEmail(verifyToken);
      setVerifyStatus("success");
      setVerifyMessage(res.message || "Your email address has been verified.");
    } catch (error) {
      setVerifyStatus("error");
      setVerifyMessage(formatRateLimitDetail(error));
    }
  };

  const onResendSubmit = handleSubmit(async (values) => {
    setResendError(null);
    setResendMessage(null);
    try {
      const res = await resendVerification(values.email);
      setResendMessage(
        res.message ||
          "If an eligible unverified merchant account exists, a new verification email has been queued.",
      );
    } catch (error) {
      setResendError(formatRateLimitDetail(error));
    }
  });

  return (
    <AuthLayout
      title="Verify your email"
      description="Confirm your merchant email address or request a new verification link."
    >
      <div className="space-y-6">
        {verifyToken ? (
          <div className="space-y-4">
            {verifyStatus === "success" ? (
              <Alert tone="success" title="Email verified">
                {verifyMessage}
              </Alert>
            ) : null}
            {verifyStatus === "error" ? (
              <Alert tone="danger" title="Verification failed">
                {verifyMessage}
              </Alert>
            ) : null}
            {verifyStatus !== "success" ? (
              <Button
                className="min-h-11 w-full"
                loading={verifyStatus === "verifying"}
                onClick={() => void handleConfirmVerification()}
              >
                Confirm email verification
              </Button>
            ) : (
              <Button asChild className="min-h-11 w-full">
                <Link to={MERCHANT_PUBLIC_ROUTES.login}>Continue to sign in</Link>
              </Button>
            )}
          </div>
        ) : null}

        <form
          onSubmit={(event) => void onResendSubmit(event)}
          noValidate
          className="space-y-4 border-t border-border pt-5 first:border-t-0 first:pt-0"
        >
          <p className="text-xs font-medium text-ink-muted">Resend verification email</p>
          {resendMessage ? (
            <Alert tone="success" title="Request accepted">
              {resendMessage}
            </Alert>
          ) : null}
          {resendError ? (
            <Alert tone="danger" title="Request failed">
              {resendError}
            </Alert>
          ) : null}

          <Field id="verify-resend-email" label="Work email" error={errors.email?.message}>
            <Input
              id="verify-resend-email"
              type="email"
              autoComplete="email"
              invalid={Boolean(errors.email)}
              className="min-h-11"
              {...register("email")}
            />
          </Field>

          <Button
            type="submit"
            variant="outline"
            className="min-h-11 w-full"
            loading={isSubmitting}
          >
            Send verification link
          </Button>
        </form>

        <p className="text-center text-xs text-ink-muted">
          <Link
            to={MERCHANT_PUBLIC_ROUTES.login}
            className="font-medium text-ink underline underline-offset-4 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
          >
            Back to sign in
          </Link>
        </p>
      </div>
    </AuthLayout>
  );
}

export function MfaChallengePage() {
  const { status, verifyMfaChallenge, recoverMfa, logout, isSigningOut, logoutError } =
    useMerchantAuth();
  const navigate = useNavigate();
  const [mode, setMode] = useState<"totp" | "recovery">("totp");
  const [serverError, setServerError] = useState<string | null>(null);

  const totpForm = useForm<MerchantTotpCodeInput>({
    resolver: zodResolver(merchantTotpCodeSchema),
    defaultValues: { code: "" },
  });

  const recoveryForm = useForm<MerchantRecoveryCodeInput>({
    resolver: zodResolver(merchantRecoveryCodeSchema),
    defaultValues: { recoveryCode: "" },
  });

  if (status === "authenticated") {
    return <Navigate to="/" replace />;
  }

  const submitTotp = totpForm.handleSubmit(async (values) => {
    setServerError(null);
    try {
      const next = await verifyMfaChallenge(values.code);
      if (next === "authenticated") {
        navigate("/", { replace: true });
      }
    } catch (error) {
      setServerError(formatRateLimitDetail(error));
    }
  });

  const submitRecovery = recoveryForm.handleSubmit(async (values) => {
    setServerError(null);
    try {
      const next = await recoverMfa(values.recoveryCode);
      if (next === "authenticated") {
        navigate("/", { replace: true });
      }
    } catch (error) {
      setServerError(formatRateLimitDetail(error));
    }
  });

  return (
    <AuthLayout
      title="Two-step verification"
      description="Complete the security challenge before accessing operational merchant routes."
    >
      <div className="space-y-4">
        <div className="flex items-center gap-2 rounded-[6px] border border-border bg-surface-subtle px-3 py-2 text-xs text-ink-muted">
          <ShieldCheck className="h-4 w-4 shrink-0 text-ink" aria-hidden="true" />
          <span>Operational workspace access remains locked until verification succeeds.</span>
        </div>

        {logoutError ? (
          <Alert tone="danger" title="Sign-out issue">
            {logoutError}
          </Alert>
        ) : null}

        {serverError ? (
          <Alert tone="danger" title="Verification failed">
            {serverError}
          </Alert>
        ) : null}

        {mode === "totp" ? (
          <form onSubmit={(event) => void submitTotp(event)} noValidate className="space-y-4">
            <Field
              id="mfa-totp-code"
              label="6-digit authenticator code"
              description="Paste or enter the code from your authenticator app."
              error={totpForm.formState.errors.code?.message}
            >
              <Input
                id="mfa-totp-code"
                type="text"
                inputMode="numeric"
                autoComplete="one-time-code"
                maxLength={6}
                invalid={Boolean(totpForm.formState.errors.code)}
                className="min-h-11 font-mono tracking-[0.2em]"
                {...totpForm.register("code")}
              />
            </Field>
            <Button
              type="submit"
              className="min-h-11 w-full"
              loading={totpForm.formState.isSubmitting}
            >
              Verify code
            </Button>
          </form>
        ) : (
          <form onSubmit={(event) => void submitRecovery(event)} noValidate className="space-y-4">
            <Field
              id="mfa-recovery-code"
              label="Single-use recovery code"
              description="Enter one unused MFA recovery code saved during enrollment."
              error={recoveryForm.formState.errors.recoveryCode?.message}
            >
              <Input
                id="mfa-recovery-code"
                type="text"
                autoComplete="off"
                invalid={Boolean(recoveryForm.formState.errors.recoveryCode)}
                className="min-h-11 font-mono"
                {...recoveryForm.register("recoveryCode")}
              />
            </Field>
            <Button
              type="submit"
              className="min-h-11 w-full"
              loading={recoveryForm.formState.isSubmitting}
            >
              Verify recovery code
            </Button>
          </form>
        )}

        <div className="flex flex-wrap items-center justify-between gap-2 border-t border-border pt-4 text-xs">
          <button
            type="button"
            onClick={() => {
              setServerError(null);
              setMode((prev) => (prev === "totp" ? "recovery" : "totp"));
            }}
            className="font-medium text-ink underline underline-offset-4 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
          >
            {mode === "totp" ? "Use recovery code instead" : "Use authenticator code instead"}
          </button>

          <button
            type="button"
            disabled={isSigningOut}
            onClick={() => {
              void logout().then((res) => {
                if (res.ok) navigate(MERCHANT_PUBLIC_ROUTES.login, { replace: true });
              });
            }}
            className="font-medium text-ink-muted underline-offset-4 hover:text-ink hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus disabled:opacity-50"
          >
            {isSigningOut ? "Signing out…" : "Sign out"}
          </button>
        </div>
      </div>
    </AuthLayout>
  );
}

export function MfaEnrollGatePage() {
  const { identity, refreshSession, logout, isSigningOut, logoutError } = useMerchantAuth();
  const navigate = useNavigate();

  return (
    <AuthLayout
      title="MFA enrollment required"
      description="Your merchant role requires multi-factor authentication before operational routes can open."
    >
      <div className="space-y-4">
        <div className="flex items-start gap-2.5 rounded-[6px] border border-border bg-surface-subtle p-3 text-xs leading-relaxed text-ink-muted">
          <ShieldAlert className="mt-0.5 h-4 w-4 shrink-0 text-warning" aria-hidden="true" />
          <div>
            <p className="font-semibold text-ink">
              {identity?.displayName || "Authenticated merchant"}
            </p>
            <p className="mt-0.5">
              Interactive TOTP enrollment and recovery-code setup are delivered in Phase 9A.5.
              Operational modules remain blocked until MFA enrollment is completed on the backend.
            </p>
          </div>
        </div>

        {logoutError ? (
          <Alert tone="danger" title="Sign-out issue">
            {logoutError}
          </Alert>
        ) : null}

        <div className="space-y-2">
          <Button className="min-h-11 w-full" onClick={() => void refreshSession()}>
            Re-check session status
          </Button>
          <Button
            variant="outline"
            className="min-h-11 w-full"
            loading={isSigningOut}
            onClick={() => {
              void logout().then((res) => {
                if (res.ok) navigate(MERCHANT_PUBLIC_ROUTES.login, { replace: true });
              });
            }}
          >
            Sign out
          </Button>
        </div>
      </div>
    </AuthLayout>
  );
}

export function SessionExpiredPage() {
  const [searchParams] = useSearchParams();
  const next = sanitizeReturnPath(searchParams.get("next"), "/");
  const loginHref =
    next !== "/"
      ? `${MERCHANT_PUBLIC_ROUTES.login}?next=${encodeURIComponent(next)}`
      : MERCHANT_PUBLIC_ROUTES.login;

  return (
    <AuthLayout title="Session expired" description="Your merchant session is no longer active.">
      <div className="space-y-4">
        <Alert tone="warning" title="Please sign in again">
          For your security, merchant sessions expire after inactivity or credential revocation.
        </Alert>
        <Button asChild className="min-h-11 w-full">
          <Link to={loginHref}>Return to sign in</Link>
        </Button>
      </div>
    </AuthLayout>
  );
}

export function AccessUnavailablePage() {
  const { refreshSession, accessError } = useMerchantAuth();
  const navigate = useNavigate();

  return (
    <AuthLayout
      title="Access unavailable"
      description="We could not reach the merchant authentication service."
    >
      <div className="space-y-4">
        <Alert tone="warning" title="Service temporarily unavailable">
          {accessError?.detail ||
            "Please check your connection or retry after the service becomes available."}
        </Alert>
        <Button
          className="min-h-11 w-full"
          onClick={() => {
            void refreshSession().then(() => {
              navigate("/", { replace: true });
            });
          }}
        >
          Retry connection
        </Button>
      </div>
    </AuthLayout>
  );
}
