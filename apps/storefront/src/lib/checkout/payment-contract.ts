import type {
  InitiatePaymentRequest,
  PaymentAttemptResponse,
  PaymentVerificationResponse,
  VerifyPaymentRequest,
} from "@commerceos/api-client";

export type PaymentAttemptState = NonNullable<PaymentAttemptResponse["state"]>;
export type PaymentOutcomeUncertainty = NonNullable<PaymentAttemptResponse["outcomeUncertainty"]>;
export type ConfirmationPaymentStatusParam = "captured" | "authorized" | "failed" | null;

export type PaymentLifecycleState =
  | "READY_TO_PAY"
  | "LOADING_SDK"
  | "INITIATING_PAYMENT"
  | "MODAL_OPEN"
  | "VERIFYING_PAYMENT"
  | "PAYMENT_PENDING_CONFIRMATION"
  | "PAYMENT_CONFIRMED"
  | "MODAL_DISMISSED"
  | "PAYMENT_FAILED"
  | "OUTCOME_UNKNOWN"
  | "ORDER_TERMINAL";

export function parseConfirmationPaymentStatusParam(
  raw: string | string[] | null | undefined,
): ConfirmationPaymentStatusParam {
  const value = Array.isArray(raw) ? raw[0] : raw;
  const trimmed = value?.trim().toLowerCase();
  if (trimmed === "captured" || trimmed === "authorized" || trimmed === "failed") {
    return trimmed;
  }
  return null;
}

export function normalizeUuidParam(raw: string | string[] | null | undefined): string | null {
  const value = Array.isArray(raw) ? raw[0] : raw;
  const trimmed = value?.trim().toLowerCase() ?? "";
  return /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/.test(trimmed)
    ? trimmed
    : null;
}

export function buildPaymentCallbackUrl(origin: string, attemptId: string): string {
  const normalizedAttemptId = normalizeUuidParam(attemptId);
  if (!normalizedAttemptId) {
    throw new Error("Invalid payment attempt identifier.");
  }
  const cleanOrigin = origin.replace(/\/+$/, "");
  return `${cleanOrigin}/api/v1/payments/callback/${normalizedAttemptId}`;
}

export type {
  InitiatePaymentRequest,
  PaymentAttemptResponse,
  PaymentVerificationResponse,
  VerifyPaymentRequest,
};
