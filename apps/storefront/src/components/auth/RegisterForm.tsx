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
  SHOPPER_PASSWORD_MIN_LENGTH,
  validateRegisterForm,
  type AuthFieldErrors,
} from "../../lib/auth/auth-validation";
import { AuthErrorSummary } from "./AuthErrorSummary";
import { PasswordInput } from "./PasswordInput";

export interface RegisterFormProps {
  readonly clientFactory?: () => BrowserStorefrontClient;
}

export function RegisterForm({ clientFactory }: RegisterFormProps): React.JSX.Element {
  const client = React.useMemo(
    () => (clientFactory ? clientFactory() : createBrowserStorefrontClient()),
    [clientFactory],
  );

  const [displayName, setDisplayName] = React.useState("");
  const [email, setEmail] = React.useState("");
  const [password, setPassword] = React.useState("");
  const [confirmPassword, setConfirmPassword] = React.useState("");
  const [fieldErrors, setFieldErrors] = React.useState<AuthFieldErrors>({});
  const [formError, setFormError] = React.useState<string | null>(null);
  const [submitting, setSubmitting] = React.useState(false);
  const [acceptedMessage, setAcceptedMessage] = React.useState<string | null>(null);
  const [resendState, setResendState] = React.useState<"IDLE" | "SENDING" | "SENT" | "ERROR">(
    "IDLE",
  );
  const inFlightRef = React.useRef(false);

  async function handleSubmit(event: React.FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (inFlightRef.current) {
      return;
    }

    const validation = validateRegisterForm(displayName, email, password, confirmPassword);
    if (Object.keys(validation).length > 0) {
      setFieldErrors(validation);
      setFormError("Please fix the highlighted fields to create your account.");
      return;
    }

    inFlightRef.current = true;
    setSubmitting(true);
    setFieldErrors({});
    setFormError(null);

    try {
      const csrf = await client.getCsrfToken();
      const response = await client.register(
        {
          displayName: displayName.normalize("NFC").trim(),
          email: normalizeEmailInput(email),
          password,
        },
        requireCsrfToken(csrf.csrfToken),
      );
      setPassword("");
      setConfirmPassword("");
      setAcceptedMessage(
        response.message ||
          "If this email is eligible, a verification link has been sent. Please verify your email before signing in.",
      );
    } catch (error) {
      const classified = classifyAuthError(error);
      setFieldErrors(classified.fieldErrors);
      setFormError(classified.message);
    } finally {
      inFlightRef.current = false;
      setSubmitting(false);
    }
  }

  async function handleResend() {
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

  if (acceptedMessage) {
    return (
      <div className="space-y-4" data-slot="auth-verification-required">
        <Alert tone="info" title="Check your email to verify your account">
          <p className="break-words">{acceptedMessage}</p>
        </Alert>
        <Text variant="muted" className="text-sm">
          Your account is not active until you confirm your email address using the link we sent.
        </Text>
        <div className="flex flex-col gap-2.5">
          <Button asChild variant="primary" className="w-full">
            <Link href="/auth/login" prefetch={false}>
              Go to sign in
            </Link>
          </Button>
          {resendState === "SENT" ? (
            <Text variant="muted" className="text-center text-xs">
              If eligible, a fresh verification email has been requested.
            </Text>
          ) : resendState === "ERROR" ? (
            <Text variant="muted" className="text-center text-xs text-danger">
              Could not request another email right now. Please try again shortly.
            </Text>
          ) : (
            <Button
              type="button"
              variant="outline"
              className="w-full"
              loading={resendState === "SENDING"}
              loadingText="Sending"
              onClick={handleResend}
            >
              Resend verification email
            </Button>
          )}
        </div>
      </div>
    );
  }

  return (
    <form onSubmit={handleSubmit} noValidate className="space-y-4" data-slot="auth-register-form">
      <AuthErrorSummary title="Registration failed" message={formError} />

      <Field label="Full name" required error={fieldErrors.displayName} disabled={submitting}>
        <Input
          name="displayName"
          type="text"
          autoComplete="name"
          value={displayName}
          onChange={(event) => {
            setDisplayName(event.target.value);
            if (fieldErrors.displayName) {
              setFieldErrors((prev) => ({ ...prev, displayName: undefined }));
            }
          }}
        />
      </Field>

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
        autoComplete="new-password"
        description={`Use ${SHOPPER_PASSWORD_MIN_LENGTH} to 128 characters. Avoid common breached passwords or your email address.`}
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

      <PasswordInput
        name="confirmPassword"
        label="Confirm password"
        autoComplete="new-password"
        value={confirmPassword}
        error={fieldErrors.confirmPassword}
        disabled={submitting}
        onChange={(value) => {
          setConfirmPassword(value);
          if (fieldErrors.confirmPassword) {
            setFieldErrors((prev) => ({ ...prev, confirmPassword: undefined }));
          }
        }}
      />

      <Button
        type="submit"
        variant="primary"
        className="w-full"
        loading={submitting}
        loadingText="Creating account"
        data-slot="auth-register-submit"
      >
        Create account
      </Button>
    </form>
  );
}
