export interface LogicalPaymentInitiationAttempt {
  readonly orderId: string;
  readonly idempotencyKey: string;
  readonly status: "IN_PROGRESS" | "AMBIGUOUS" | "ACTIVE_ATTEMPT" | "TERMINAL";
  readonly attemptId: string | null;
  readonly createdAtMs: number;
}

export function generatePaymentIdempotencyKey(): string {
  const randomUuid =
    typeof globalThis.crypto?.randomUUID === "function"
      ? globalThis.crypto.randomUUID()
      : `${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 12)}`;
  return `cos-pay-${randomUuid}`;
}

/**
 * Allocates or reuses a payment-initiation idempotency key for an existing order:
 * - Kept strictly separate from `cos-order-*` order-placement keys.
 * - Reuses the same `idempotencyKey` on ambiguous timeout recovery or retry of an unresolved initiation.
 * - Rotates ONLY when explicitly starting a replacement payment attempt after backend FAILED/EXPIRED confirmation.
 */
export function acquirePaymentInitiationAttempt(
  current: LogicalPaymentInitiationAttempt | null,
  orderId: string,
  options: { readonly forceNewAttempt?: boolean; readonly nowMs?: number } = {},
): LogicalPaymentInitiationAttempt {
  const normalizedOrderId = orderId.trim().toLowerCase();
  const nowMs = options.nowMs ?? Date.now();

  if (current && current.orderId === normalizedOrderId) {
    if (current.status === "AMBIGUOUS") {
      return { ...current, status: "IN_PROGRESS" };
    }
    if (!options.forceNewAttempt && current.status !== "TERMINAL") {
      return { ...current, status: "IN_PROGRESS" };
    }
  }

  return {
    orderId: normalizedOrderId,
    idempotencyKey: generatePaymentIdempotencyKey(),
    status: "IN_PROGRESS",
    attemptId: null,
    createdAtMs: nowMs,
  };
}
