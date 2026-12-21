"use client";

import * as React from "react";
import { Alert, Button } from "@commerceos/ui";
import type { CheckoutErrorSummary } from "../../lib/checkout/checkout-errors";

export interface CheckoutValidationSummaryProps {
  readonly errorSummary: CheckoutErrorSummary | null;
  readonly clientErrorMessages: readonly string[];
  readonly onDismiss?: () => void;
  readonly onRefreshCart?: () => void;
}

export function CheckoutValidationSummary({
  errorSummary,
  clientErrorMessages,
  onDismiss,
  onRefreshCart,
}: CheckoutValidationSummaryProps): React.JSX.Element | null {
  if (!errorSummary && clientErrorMessages.length === 0) {
    return null;
  }

  return (
    <div className="space-y-2" data-slot="checkout-validation-summary">
      {errorSummary ? (
        <Alert
          tone={
            errorSummary.kind === "QUOTE_CHANGED" || errorSummary.kind === "VERSION_CONFLICT"
              ? "warning"
              : "danger"
          }
          title="Checkout update required"
          action={
            onDismiss ? (
              <Button type="button" variant="ghost" size="sm" onClick={onDismiss}>
                Dismiss
              </Button>
            ) : undefined
          }
        >
          <p>{errorSummary.message}</p>
          {errorSummary.violations.length > 0 ? (
            <ul className="mt-1.5 list-disc pl-5 text-xs">
              {errorSummary.violations.map((v, idx) => (
                <li key={`${v.pointer}-${idx}`}>{v.message}</li>
              ))}
            </ul>
          ) : null}
          {errorSummary.shouldRefreshCart && onRefreshCart ? (
            <div className="mt-2">
              <Button type="button" variant="outline" size="sm" onClick={onRefreshCart}>
                Refresh bag state
              </Button>
            </div>
          ) : null}
        </Alert>
      ) : null}

      {clientErrorMessages.length > 0 && !errorSummary ? (
        <Alert tone="warning" title="Please complete required checkout details">
          <ul className="list-disc pl-5 text-xs">
            {clientErrorMessages.map((msg) => (
              <li key={msg}>{msg}</li>
            ))}
          </ul>
        </Alert>
      ) : null}
    </div>
  );
}
