"use client";

import * as React from "react";
import { Alert } from "@commerceos/ui";

export interface AuthErrorSummaryProps {
  readonly title?: string;
  readonly message: string | null;
  readonly children?: React.ReactNode;
}

export function AuthErrorSummary({
  title = "Unable to continue",
  message,
  children,
}: AuthErrorSummaryProps): React.JSX.Element | null {
  if (!message) {
    return null;
  }
  return (
    <Alert tone="danger" title={title} data-slot="auth-error-summary">
      <p className="break-words">{message}</p>
      {children}
    </Alert>
  );
}
