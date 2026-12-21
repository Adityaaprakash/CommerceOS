import type { OrderPlacementResponse } from "./checkout-contract";

export const PAYMENT_POLL_BACKOFF_MS: readonly number[] = [2_000, 3_000, 5_000, 8_000, 10_000];
export const DEFAULT_PAYMENT_POLL_MAX_DURATION_MS = 60_000;

export function getNextPollDelayMs(attemptIndex: number, retryAfterSeconds?: number): number {
  if (
    typeof retryAfterSeconds === "number" &&
    Number.isFinite(retryAfterSeconds) &&
    retryAfterSeconds > 0
  ) {
    return Math.min(Math.max(Math.round(retryAfterSeconds * 1000), 1_000), 30_000);
  }
  const idx = Math.min(Math.max(0, attemptIndex), PAYMENT_POLL_BACKOFF_MS.length - 1);
  return PAYMENT_POLL_BACKOFF_MS[idx]!;
}

export function isTerminalOrderPaymentStatus(
  status: OrderPlacementResponse["status"] | undefined,
): boolean {
  return (
    status === "CONFIRMED" ||
    status === "PROCESSING" ||
    status === "COMPLETED" ||
    status === "CANCELLED" ||
    status === "EXPIRED" ||
    status === "RTO_RETURNED"
  );
}

export function isOrderConfirmedOrPaidStatus(
  status: OrderPlacementResponse["status"] | undefined,
): boolean {
  return status === "CONFIRMED" || status === "PROCESSING" || status === "COMPLETED";
}

export function isOrderTerminalFailedStatus(
  status: OrderPlacementResponse["status"] | undefined,
): boolean {
  return status === "CANCELLED" || status === "EXPIRED" || status === "RTO_RETURNED";
}
