"use client";

import * as React from "react";
import Link from "next/link";
import { Alert, Button } from "@commerceos/ui";
import type { CartMergeBannerState } from "../../lib/cart/cart-merge";

export interface CartMergeBannerProps {
  readonly mergeState: CartMergeBannerState;
  readonly isRetrying?: boolean;
  readonly showReviewLink?: boolean;
  readonly onRetry?: () => void;
  readonly onDismiss?: () => void;
  readonly onNavigate?: () => void;
}

export function CartMergeBanner({
  mergeState,
  isRetrying = false,
  showReviewLink = false,
  onRetry,
  onDismiss,
  onNavigate,
}: CartMergeBannerProps): React.JSX.Element | null {
  if (mergeState.status === "NOT_REQUIRED" || mergeState.status === "READY") {
    return null;
  }

  if (mergeState.status === "MERGING") {
    return (
      <Alert tone="info" title="Combining your shopping bags" data-slot="cart-merge-banner">
        Please wait while we synchronize your guest and account bags with the server.
      </Alert>
    );
  }

  const isWarning =
    mergeState.status === "MERGED_WITH_WARNINGS" ||
    mergeState.status === "RETRY_REQUIRED" ||
    mergeState.status === "OUTCOME_UNKNOWN";
  const isError = mergeState.status === "TERMINAL_ERROR";
  const tone = isError ? "danger" : isWarning ? "warning" : "success";

  const title =
    mergeState.status === "MERGED"
      ? "Shopping bags combined"
      : mergeState.status === "MERGED_WITH_WARNINGS"
        ? "Shopping bags combined with updates"
        : mergeState.status === "OUTCOME_UNKNOWN"
          ? "Could not confirm bag combination"
          : mergeState.status === "RETRY_REQUIRED"
            ? "Guest bag preserved — retry needed"
            : "Could not combine shopping bags";

  const canRetry =
    (mergeState.status === "RETRY_REQUIRED" ||
      mergeState.status === "OUTCOME_UNKNOWN" ||
      mergeState.status === "TERMINAL_ERROR") &&
    Boolean(onRetry);

  return (
    <Alert
      tone={tone}
      title={title}
      data-slot="cart-merge-banner"
      data-merge-status={mergeState.status}
      action={
        onDismiss && mergeState.status !== "RETRY_REQUIRED" ? (
          <Button type="button" variant="ghost" size="sm" onClick={onDismiss}>
            Dismiss
          </Button>
        ) : undefined
      }
    >
      <div className="space-y-2">
        {mergeState.message ? <p className="break-words">{mergeState.message}</p> : null}

        {mergeState.warnings.length > 0 ? (
          <ul className="list-disc space-y-1 pl-4 text-xs" data-slot="cart-merge-warnings">
            {mergeState.warnings.map((w, idx) => (
              <li key={`${w.itemId ?? "cart"}-${w.reasonCode}-${idx}`}>{w.message}</li>
            ))}
          </ul>
        ) : null}

        {canRetry || showReviewLink ? (
          <div className="flex flex-wrap gap-2 pt-1">
            {canRetry ? (
              <Button
                type="button"
                variant="outline"
                size="sm"
                loading={isRetrying}
                loadingText="Checking bag"
                onClick={onRetry}
                data-slot="cart-merge-retry-btn"
              >
                {mergeState.status === "OUTCOME_UNKNOWN" ? "Check bag status" : "Retry bag merge"}
              </Button>
            ) : null}
            {showReviewLink ? (
              <Button asChild variant="outline" size="sm">
                <Link href="/cart" prefetch={false} onClick={onNavigate}>
                  Review shopping bag
                </Link>
              </Button>
            ) : null}
          </div>
        ) : null}
      </div>
    </Alert>
  );
}
