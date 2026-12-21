"use client";

import * as React from "react";
import { Alert, Button } from "@commerceos/ui";
import type { CartServiceStatus, CartWarningModel } from "../../lib/cart/cart-contract";
import type { CartErrorSummary } from "../../lib/cart/cart-errors";

export interface CartIssueBannerProps {
  readonly cartStatus: CartServiceStatus | "LOADING";
  readonly lastError: CartErrorSummary | null;
  readonly warnings: readonly CartWarningModel[];
  readonly hasUnavailableItems: boolean;
  readonly onRefresh?: () => void;
  readonly onDismissError?: () => void;
}

export function CartIssueBanner({
  cartStatus,
  lastError,
  warnings,
  hasUnavailableItems,
  onRefresh,
  onDismissError,
}: CartIssueBannerProps): React.JSX.Element | null {
  if (cartStatus === "UNAVAILABLE") {
    return (
      <Alert
        tone="danger"
        data-slot="cart-issue-banner"
        title="Shopping bag service temporarily unavailable"
        action={
          onRefresh ? (
            <Button type="button" variant="outline" size="sm" onClick={onRefresh}>
              Retry
            </Button>
          ) : undefined
        }
      >
        We could not load your latest bag right now. Please retry in a moment.
      </Alert>
    );
  }

  if (cartStatus === "EXPIRED") {
    return (
      <Alert tone="warning" data-slot="cart-issue-banner" title="Shopping bag session expired">
        Your previous guest bag session expired and has been safely reset. You can continue shopping
        anytime.
      </Alert>
    );
  }

  const nodes: React.ReactNode[] = [];

  if (lastError) {
    nodes.push(
      <Alert
        key="cart-error"
        tone={lastError.kind === "VERSION_CONFLICT" ? "warning" : "danger"}
        data-slot="cart-error-banner"
        title={
          lastError.kind === "VERSION_CONFLICT"
            ? "Bag updated"
            : lastError.kind === "STOCK_UNAVAILABLE"
              ? "Quantity unavailable"
              : "Could not update bag"
        }
        action={
          onDismissError ? (
            <Button type="button" variant="ghost" size="sm" onClick={onDismissError}>
              Dismiss
            </Button>
          ) : undefined
        }
      >
        {lastError.message}
      </Alert>,
    );
  }

  if (warnings.length > 0 || hasUnavailableItems) {
    const messages =
      warnings.length > 0
        ? warnings.map((w, idx) => (
            <li key={`${w.itemId ?? "cart"}-${w.reasonCode}-${idx}`}>{w.message}</li>
          ))
        : [
            <li key="unavailable">
              One or more items in your bag are currently unavailable or exceed stock. Adjust
              quantity or remove unavailable items to proceed.
            </li>,
          ];

    nodes.push(
      <Alert
        key="cart-warnings"
        tone="warning"
        data-slot="cart-warning-banner"
        title="Action needed on items in your bag"
        action={
          onRefresh ? (
            <Button type="button" variant="outline" size="sm" onClick={onRefresh}>
              Refresh
            </Button>
          ) : undefined
        }
      >
        <ul className="list-disc space-y-1 pl-4">{messages}</ul>
      </Alert>,
    );
  }

  if (nodes.length === 0) {
    return null;
  }

  return <div className="space-y-3">{nodes}</div>;
}
