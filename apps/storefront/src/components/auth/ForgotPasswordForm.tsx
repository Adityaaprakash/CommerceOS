"use client";

import * as React from "react";
import { Alert, Button, Field, Input } from "@commerceos/ui";
import {
  createBrowserStorefrontClient,
  type BrowserStorefrontClient,
} from "../../lib/api/browser-client";
import {
  classifyAuthError,
  normalizeEmailInput,
  requireCsrfToken,
  validateEmailField,
} from "../../lib/auth/auth-validation";
import { AuthErrorSummary } from "./AuthErrorSummary";

export interface ForgotPasswordFormProps {
  readonly clientFactory?: () => BrowserStorefrontClient;
}

export function ForgotPasswordForm({ clientFactory }: ForgotPasswordFormProps): React.JSX.Element {
  const client = React.useMemo(
    () => (clientFactory ? clientFactory() : createBrowserStorefrontClient()),
    [clientFactory],
  );

  const [email, setEmail] = React.useState("");
  const [emailError, setEmailError] = React.useState<string | null>(null);
  const [formError, setFormError] = React.useState<string | null>(null);
  const [submitting, setSubmitting] = React.useState(false);
  const [acceptedMsg, setAcceptedMsg] = React.useState<string | null>(null);
  const inFlightRef = React.useRef(false);

  async function handleSubmit(event: React.FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (inFlightRef.current) {
      return;
    }

    const validationError = validateEmailField(email);
    if (validationError) {
      setEmailError(validationError);
      setFormError(null);
      return;
    }

    inFlightRef.current = true;
    setSubmitting(true);
    setEmailError(null);
    setFormError(null);

    try {
      const csrf = await client.getCsrfToken();
      const res = await client.requestPasswordReset(
        { email: normalizeEmailInput(email) },
        requireCsrfToken(csrf.csrfToken),
      );
      setAcceptedMsg(
        res.message ||
          "If an active account matches that email address, we have sent password reset instructions.",
      );
    } catch (error) {
      const classified = classifyAuthError(error);
      setFormError(classified.message);
    } finally {
      inFlightRef.current = false;
      setSubmitting(false);
    }
  }

  if (acceptedMsg) {
    return (
      <div className="space-y-4" data-slot="auth-forgot-password-accepted">
        <Alert tone="info" title="Check your email">
          <p className="break-words">{acceptedMsg}</p>
        </Alert>
      </div>
    );
  }

  return (
    <form
      onSubmit={handleSubmit}
      noValidate
      className="space-y-4"
      data-slot="auth-forgot-password-form"
    >
      <AuthErrorSummary title="Request failed" message={formError} />

      <Field
        label="Email address"
        required
        description="We will email a single-use password reset link if an account exists."
        error={emailError ?? undefined}
        disabled={submitting}
      >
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
            if (emailError) setEmailError(null);
          }}
        />
      </Field>

      <Button
        type="submit"
        variant="primary"
        className="w-full"
        loading={submitting}
        loadingText="Sending reset link"
        data-slot="auth-forgot-password-submit"
      >
        Send reset link
      </Button>
    </form>
  );
}
