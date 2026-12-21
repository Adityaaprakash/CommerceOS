"use client";

import * as React from "react";
import Link from "next/link";
import { Alert, Button } from "@commerceos/ui";
import {
  createBrowserStorefrontClient,
  type BrowserStorefrontClient,
} from "../../lib/api/browser-client";
import {
  classifyAuthError,
  requireCsrfToken,
  SHOPPER_PASSWORD_MIN_LENGTH,
  validateResetPasswordForm,
  type AuthFieldErrors,
} from "../../lib/auth/auth-validation";
import { AuthErrorSummary } from "./AuthErrorSummary";
import { PasswordInput } from "./PasswordInput";
import { useShopperSession } from "./ShopperSessionProvider";

export interface ResetPasswordFormProps {
  readonly initialToken?: string | null;
  readonly clientFactory?: () => BrowserStorefrontClient;
}

export function ResetPasswordForm({
  initialToken,
  clientFactory,
}: ResetPasswordFormProps): React.JSX.Element {
  const { setSession } = useShopperSession();
  const client = React.useMemo(
    () => (clientFactory ? clientFactory() : createBrowserStorefrontClient()),
    [clientFactory],
  );

  const [token] = React.useState(() => initialToken?.trim() ?? "");
  const [newPassword, setNewPassword] = React.useState("");
  const [confirmPassword, setConfirmPassword] = React.useState("");
  const [fieldErrors, setFieldErrors] = React.useState<AuthFieldErrors>({});
  const [formError, setFormError] = React.useState<string | null>(null);
  const [invalidToken, setInvalidToken] = React.useState(() => (initialToken?.trim() ?? "") === "");
  const [submitting, setSubmitting] = React.useState(false);
  const [completed, setCompleted] = React.useState(false);
  const inFlightRef = React.useRef(false);

  React.useEffect(() => {
    if (typeof window !== "undefined" && window.location.search.includes("token=")) {
      window.history.replaceState(null, "", window.location.pathname);
    }
  }, []);

  async function handleSubmit(event: React.FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (inFlightRef.current) {
      return;
    }

    const validation = validateResetPasswordForm(token, newPassword, confirmPassword);
    if (Object.keys(validation).length > 0) {
      setFieldErrors(validation);
      if (validation.token) {
        setInvalidToken(true);
        setFormError(validation.token);
      } else {
        setFormError("Please fix the highlighted fields to update your password.");
      }
      return;
    }

    inFlightRef.current = true;
    setSubmitting(true);
    setFieldErrors({});
    setFormError(null);

    try {
      const csrf = await client.getCsrfToken();
      await client.resetPassword({ token, newPassword }, requireCsrfToken(csrf.csrfToken));
      setNewPassword("");
      setConfirmPassword("");
      setSession({ status: "ANONYMOUS" });
      setCompleted(true);
    } catch (error) {
      const classified = classifyAuthError(error);
      setFieldErrors(classified.fieldErrors);
      setFormError(classified.message);
      setInvalidToken(classified.isInvalidToken);
    } finally {
      inFlightRef.current = false;
      setSubmitting(false);
    }
  }

  if (completed) {
    return (
      <div className="space-y-4" data-slot="auth-reset-success">
        <Alert tone="success" title="Password updated">
          Your password has been reset and all existing sessions have been signed out. Sign in with
          your new password to continue.
        </Alert>
        <Button asChild variant="primary" className="w-full">
          <Link href="/auth/login" prefetch={false}>
            Sign in
          </Link>
        </Button>
      </div>
    );
  }

  if (invalidToken && !newPassword && !confirmPassword) {
    return (
      <div className="space-y-4" data-slot="auth-reset-invalid">
        <Alert tone="danger" title="Reset link unavailable">
          {formError || "This password reset link is missing, invalid, or has expired."}
        </Alert>
        <Button asChild variant="primary" className="w-full">
          <Link href="/auth/forgot-password" prefetch={false}>
            Request a new reset link
          </Link>
        </Button>
      </div>
    );
  }

  return (
    <form onSubmit={handleSubmit} noValidate className="space-y-4" data-slot="auth-reset-form">
      <AuthErrorSummary
        title={invalidToken ? "Reset link expired or used" : "Could not update password"}
        message={formError}
      >
        {invalidToken ? (
          <div className="mt-2">
            <Link
              href="/auth/forgot-password"
              prefetch={false}
              className="text-xs font-medium underline underline-offset-4"
            >
              Request a new password reset link
            </Link>
          </div>
        ) : null}
      </AuthErrorSummary>

      <PasswordInput
        name="newPassword"
        label="New password"
        autoComplete="new-password"
        description={`Use ${SHOPPER_PASSWORD_MIN_LENGTH} to 128 characters. Avoid common breached passwords.`}
        value={newPassword}
        error={fieldErrors.password}
        disabled={submitting}
        onChange={(value) => {
          setNewPassword(value);
          if (fieldErrors.password) {
            setFieldErrors((prev) => ({ ...prev, password: undefined }));
          }
        }}
      />

      <PasswordInput
        name="confirmPassword"
        label="Confirm new password"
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
        loadingText="Updating password"
        data-slot="auth-reset-submit"
      >
        Reset password
      </Button>
    </form>
  );
}
