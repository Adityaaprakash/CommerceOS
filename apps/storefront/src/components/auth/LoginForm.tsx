"use client";

import * as React from "react";
import Link from "next/link";
import { useRouter } from "next/navigation";
import type { SessionResponse } from "@commerceos/api-client";
import { Alert, Button, Field, Input } from "@commerceos/ui";
import {
  createBrowserStorefrontClient,
  type BrowserStorefrontClient,
} from "../../lib/api/browser-client";
import { resolveSafeAuthRedirect } from "../../lib/auth/auth-redirects";
import { toSafeShopperSession } from "../../lib/auth/auth-session-transition";
import {
  classifyAuthError,
  normalizeEmailInput,
  requireCsrfToken,
  validateLoginForm,
  type AuthFieldErrors,
} from "../../lib/auth/auth-validation";
import { useCart } from "../cart/CartProvider";
import { AuthErrorSummary } from "./AuthErrorSummary";
import { PasswordInput } from "./PasswordInput";
import { useShopperSession } from "./ShopperSessionProvider";

export interface LoginFormProps {
  readonly nextPath?: string | null;
  readonly sessionExpiredNotice?: boolean;
  readonly clientFactory?: () => BrowserStorefrontClient;
  readonly onAuthenticated?: (response: SessionResponse) => void | Promise<void>;
}

export function LoginForm({
  nextPath,
  sessionExpiredNotice = false,
  clientFactory,
  onAuthenticated,
}: LoginFormProps): React.JSX.Element {
  const router = useRouter();
  const { session, setSession } = useShopperSession();
  const { handlePostLoginCartMerge } = useCart();
  const client = React.useMemo(
    () => (clientFactory ? clientFactory() : createBrowserStorefrontClient()),
    [clientFactory],
  );

  const safeNext = resolveSafeAuthRedirect(nextPath, "/");
  const [email, setEmail] = React.useState("");
  const [password, setPassword] = React.useState("");
  const [fieldErrors, setFieldErrors] = React.useState<AuthFieldErrors>({});
  const [formError, setFormError] = React.useState<string | null>(null);
  const [needsVerification, setNeedsVerification] = React.useState(false);
  const [resendState, setResendState] = React.useState<"IDLE" | "SENDING" | "SENT" | "ERROR">(
    "IDLE",
  );
  const [submitting, setSubmitting] = React.useState(false);
  const inFlightRef = React.useRef(false);

  async function handleSubmit(event: React.FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (inFlightRef.current) {
      return;
    }

    const validation = validateLoginForm(email, password);
    if (Object.keys(validation).length > 0) {
      setFieldErrors(validation);
      setFormError("Please fix the highlighted fields to sign in.");
      setNeedsVerification(false);
      return;
    }

    inFlightRef.current = true;
    setSubmitting(true);
    setFieldErrors({});
    setFormError(null);
    setNeedsVerification(false);
    setResendState("IDLE");

    try {
      const csrf = await client.getCsrfToken();
      const response = await client.login(
        { email: normalizeEmailInput(email), password },
        requireCsrfToken(csrf.csrfToken),
      );
      setPassword("");
      setSession(toSafeShopperSession(response));
      await handlePostLoginCartMerge(response);
      if (onAuthenticated) {
        await onAuthenticated(response);
      }
      router.push(safeNext);
      router.refresh();
    } catch (error) {
      const classified = classifyAuthError(error);
      setFieldErrors(classified.fieldErrors);
      setFormError(classified.message);
      setNeedsVerification(classified.isVerificationRequired);
    } finally {
      inFlightRef.current = false;
      setSubmitting(false);
    }
  }

  async function handleResendVerification() {
    const normalized = normalizeEmailInput(email);
    if (!normalized || resendState === "SENDING") {
      return;
    }
    setResendState("SENDING");
    try {
      const csrf = await client.getCsrfToken();
      await client.resendVerification({ email: normalized }, requireCsrfToken(csrf.csrfToken));
      setResendState("SENT");
    } catch {
      setResendState("ERROR");
    }
  }

  if (session.status === "AUTHENTICATED") {
    return (
      <div className="space-y-4" data-slot="auth-already-signed-in">
        <Alert tone="success" title="You are already signed in">
          Signed in as <span className="font-medium">{session.shopper.displayName}</span>.
        </Alert>
        <Button
          type="button"
          variant="primary"
          className="w-full"
          onClick={() => router.push(safeNext)}
        >
          Continue
        </Button>
      </div>
    );
  }

  return (
    <form onSubmit={handleSubmit} noValidate className="space-y-4" data-slot="auth-login-form">
      {sessionExpiredNotice || session.status === "SESSION_EXPIRED" ? (
        <Alert tone="warning" title="Session expired">
          Your previous session has ended. Sign in again to continue.
        </Alert>
      ) : null}

      <AuthErrorSummary
        title={needsVerification ? "Email verification required" : "Sign in failed"}
        message={formError}
      >
        {needsVerification ? (
          <div className="mt-2 space-y-2">
            {resendState === "SENT" ? (
              <p className="text-xs font-medium">
                If an unverified account exists for this email, a new verification link has been
                sent.
              </p>
            ) : resendState === "ERROR" ? (
              <p className="text-xs font-medium">
                Could not resend verification email right now. Please try again shortly.
              </p>
            ) : (
              <Button
                type="button"
                variant="outline"
                size="sm"
                loading={resendState === "SENDING"}
                loadingText="Sending"
                onClick={handleResendVerification}
                data-slot="auth-resend-verification-btn"
              >
                Resend verification email
              </Button>
            )}
          </div>
        ) : null}
      </AuthErrorSummary>

      <Field label="Email address" required error={fieldErrors.email} disabled={submitting}>
        <Input
          name="email"
          type="email"
          inputMode="email"
          autoComplete="email"
          autoCapitalize="none"
          autoCorrect="off"
          spellCheck={false}
          value={email}
          onChange={(event) => {
            setEmail(event.target.value);
            if (fieldErrors.email) {
              setFieldErrors((prev) => ({ ...prev, email: undefined }));
            }
          }}
        />
      </Field>

      <PasswordInput
        name="password"
        label="Password"
        autoComplete="current-password"
        value={password}
        error={fieldErrors.password}
        disabled={submitting}
        onChange={(value) => {
          setPassword(value);
          if (fieldErrors.password) {
            setFieldErrors((prev) => ({ ...prev, password: undefined }));
          }
        }}
      />

      <div className="flex items-center justify-end">
        <Link
          href="/auth/forgot-password"
          prefetch={false}
          className="text-xs font-medium text-ink-muted underline-offset-4 hover:text-ink hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
        >
          Forgot password?
        </Link>
      </div>

      <Button
        type="submit"
        variant="primary"
        className="w-full"
        loading={submitting}
        loadingText="Signing in"
        data-slot="auth-login-submit"
      >
        Sign in
      </Button>
    </form>
  );
}
