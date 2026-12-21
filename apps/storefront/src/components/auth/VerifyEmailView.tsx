"use client";

import * as React from "react";
import Link from "next/link";
import { Alert, Button, Field, Input, Text } from "@commerceos/ui";
import {
  createBrowserStorefrontClient,
  type BrowserStorefrontClient,
} from "../../lib/api/browser-client";
import {
  classifyAuthError,
  normalizeEmailInput,
  requireCsrfToken,
  validateEmailField,
  validateOneTimeToken,
} from "../../lib/auth/auth-validation";

export interface VerifyEmailViewProps {
  readonly initialToken?: string | null;
  readonly clientFactory?: () => BrowserStorefrontClient;
}

type VerifyState =
  | { readonly status: "IDLE" }
  | { readonly status: "VERIFYING" }
  | { readonly status: "VERIFIED"; readonly message: string }
  | { readonly status: "FAILED"; readonly message: string };

export function VerifyEmailView({
  initialToken,
  clientFactory,
}: VerifyEmailViewProps): React.JSX.Element {
  const client = React.useMemo(
    () => (clientFactory ? clientFactory() : createBrowserStorefrontClient()),
    [clientFactory],
  );

  const [state, setState] = React.useState<VerifyState>(() => {
    const trimmed = initialToken?.trim() ?? "";
    if (!trimmed) {
      return { status: "IDLE" };
    }
    if (validateOneTimeToken(trimmed)) {
      return { status: "FAILED", message: "Verification link is invalid or incomplete." };
    }
    return { status: "VERIFYING" };
  });
  const [resendEmail, setResendEmail] = React.useState("");
  const [resendError, setResendError] = React.useState<string | null>(null);
  const [resendStatus, setResendStatus] = React.useState<"IDLE" | "SENDING" | "SENT" | "ERROR">(
    "IDLE",
  );
  const [resendMsg, setResendMsg] = React.useState<string | null>(null);

  const consumedRef = React.useRef(false);
  const resendInFlightRef = React.useRef(false);

  React.useEffect(() => {
    if (consumedRef.current) {
      return;
    }
    const trimmed = initialToken?.trim() ?? "";
    if (!trimmed) {
      return;
    }
    consumedRef.current = true;

    // Remove the one-time token from the browser URL bar immediately after reading it
    if (typeof window !== "undefined" && window.location.search.includes("token=")) {
      window.history.replaceState(null, "", window.location.pathname);
    }

    if (validateOneTimeToken(trimmed)) {
      return;
    }

    (async () => {
      try {
        const csrf = await client.getCsrfToken();
        const res = await client.verifyEmail({ token: trimmed }, requireCsrfToken(csrf.csrfToken));
        setState({
          status: "VERIFIED",
          message: res.message || "Your email address has been verified. You can now sign in.",
        });
      } catch (error) {
        const classified = classifyAuthError(error);
        setState({
          status: "FAILED",
          message: classified.message,
        });
      }
    })();
  }, [client, initialToken]);

  async function handleResend(event: React.FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (resendInFlightRef.current) {
      return;
    }
    const err = validateEmailField(resendEmail);
    if (err) {
      setResendError(err);
      return;
    }
    resendInFlightRef.current = true;
    setResendStatus("SENDING");
    setResendError(null);
    setResendMsg(null);
    try {
      const csrf = await client.getCsrfToken();
      const res = await client.resendVerification(
        { email: normalizeEmailInput(resendEmail) },
        requireCsrfToken(csrf.csrfToken),
      );
      setResendStatus("SENT");
      setResendMsg(
        res.message || "If an unverified account exists for this email, a new link has been sent.",
      );
    } catch (error) {
      const classified = classifyAuthError(error);
      setResendStatus("ERROR");
      setResendMsg(classified.message);
    } finally {
      resendInFlightRef.current = false;
    }
  }

  return (
    <div className="space-y-5" data-slot="auth-verify-email-view">
      {state.status === "VERIFYING" ? (
        <Alert tone="info" title="Verifying your email">
          Please wait while we confirm your verification link.
        </Alert>
      ) : null}

      {state.status === "VERIFIED" ? (
        <div className="space-y-4" data-slot="auth-verify-success">
          <Alert tone="success" title="Email verified">
            {state.message}
          </Alert>
          <Button asChild variant="primary" className="w-full">
            <Link href="/auth/login" prefetch={false}>
              Sign in
            </Link>
          </Button>
        </div>
      ) : null}

      {state.status === "FAILED" ? (
        <Alert
          tone="danger"
          title="Verification could not be completed"
          data-slot="auth-verify-error"
        >
          {state.message}
        </Alert>
      ) : null}

      {state.status !== "VERIFIED" ? (
        <form onSubmit={handleResend} noValidate className="space-y-4">
          <Text variant="muted" className="text-sm">
            Need a new verification link? Enter your email address below.
          </Text>

          {resendStatus === "SENT" && resendMsg ? (
            <Alert tone="info" title="Request received">
              {resendMsg}
            </Alert>
          ) : null}
          {resendStatus === "ERROR" && resendMsg ? (
            <Alert tone="danger" title="Unable to resend">
              {resendMsg}
            </Alert>
          ) : null}

          <Field
            label="Email address"
            required
            error={resendError ?? undefined}
            disabled={resendStatus === "SENDING"}
          >
            <Input
              name="email"
              type="email"
              inputMode="email"
              autoComplete="email"
              value={resendEmail}
              onChange={(event) => {
                setResendEmail(event.target.value);
                if (resendError) setResendError(null);
              }}
            />
          </Field>

          <Button
            type="submit"
            variant="outline"
            className="w-full"
            loading={resendStatus === "SENDING"}
            loadingText="Sending"
          >
            Resend verification email
          </Button>
        </form>
      ) : null}
    </div>
  );
}
