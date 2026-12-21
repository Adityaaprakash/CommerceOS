import type {
  CheckoutPaymentMethod,
  OrderPlacementResponse,
  Phase8E4OrderSubmissionHandoff,
  PlaceOrderRequest,
} from "./checkout-contract";
import type { OrderPlacementErrorSummary } from "./checkout-errors";
import type { CheckoutReadinessState } from "./checkout-readiness";

export type OrderSubmissionState =
  | "IDLE"
  | "READY"
  | "SUBMITTING"
  | "QUOTE_CHANGED"
  | "REVALIDATION_REQUIRED"
  | "OUTCOME_UNKNOWN"
  | "ORDER_CREATED"
  | "RECOVERABLE_ERROR"
  | "TERMINAL_ERROR";

export interface LogicalOrderAttempt {
  readonly idempotencyKey: string;
  readonly canonicalSignature: string;
  readonly quoteId: string;
  readonly cartId: string;
  readonly cartVersion: number;
  readonly paymentMethod: CheckoutPaymentMethod;
  readonly request: PlaceOrderRequest;
  readonly expectedGrandTotalMinor: number;
  readonly status: "IN_PROGRESS" | "AMBIGUOUS" | "REJECTED";
  readonly createdAtMs: number;
}

export type OrderAttemptAcquisition =
  | {
      readonly mode: "NEW" | "REUSE";
      readonly attempt: LogicalOrderAttempt;
    }
  | {
      readonly mode: "RESUME_AMBIGUOUS";
      readonly attempt: LogicalOrderAttempt;
    };

export function generateOrderIdempotencyKey(): string {
  const randomUuid =
    typeof globalThis.crypto?.randomUUID === "function"
      ? globalThis.crypto.randomUUID()
      : `${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 12)}`;
  return `cos-order-${randomUuid}`;
}

/**
 * Computes a canonical payload signature matching backend `CheckoutOrderService` requestHash inputs
 * (`tenantId|actorScope|quoteId|paymentMethod|emailHint|phoneHint` scoped to cart/version).
 */
export function computeOrderAttemptSignature(handoff: Phase8E4OrderSubmissionHandoff): string {
  return [
    handoff.cartId.trim().toLowerCase(),
    String(handoff.cartVersion),
    handoff.quoteId.trim().toLowerCase(),
    handoff.paymentMethod,
    (handoff.placeOrderRequest.contactEmail ?? "").trim().toLowerCase(),
    (handoff.placeOrderRequest.contactPhone ?? "").trim(),
  ].join("|");
}

/**
 * Allocates or reuses an operation-scoped idempotency key for a logical order submission:
 * - Unresolved `AMBIGUOUS` attempts block silent key rotation even if form inputs change.
 * - Retries of an unresolved matching request reuse the exact same `idempotencyKey`.
 * - Only resolved pre-order rejections or fresh quotes with unchanged ambiguity allocate a new key.
 */
export function acquireOrderPlacementAttempt(
  currentAttempt: LogicalOrderAttempt | null,
  handoff: Phase8E4OrderSubmissionHandoff,
  nowMs: number = Date.now(),
): OrderAttemptAcquisition {
  if (currentAttempt && currentAttempt.status === "AMBIGUOUS") {
    return {
      mode: "RESUME_AMBIGUOUS",
      attempt: currentAttempt,
    };
  }

  const canonicalSignature = computeOrderAttemptSignature(handoff);
  if (
    currentAttempt &&
    currentAttempt.status !== "REJECTED" &&
    currentAttempt.canonicalSignature === canonicalSignature
  ) {
    return {
      mode: "REUSE",
      attempt: {
        ...currentAttempt,
        status: "IN_PROGRESS",
      },
    };
  }

  return {
    mode: "NEW",
    attempt: {
      idempotencyKey: generateOrderIdempotencyKey(),
      canonicalSignature,
      quoteId: handoff.quoteId,
      cartId: handoff.cartId,
      cartVersion: handoff.cartVersion,
      paymentMethod: handoff.paymentMethod,
      request: handoff.placeOrderRequest,
      expectedGrandTotalMinor: handoff.expectedGrandTotal.amountMinor,
      status: "IN_PROGRESS",
      createdAtMs: nowMs,
    },
  };
}

export interface ResolveOrderSubmissionStateInput {
  readonly readiness: CheckoutReadinessState;
  readonly isSubmitting: boolean;
  readonly pendingAmbiguousAttempt: LogicalOrderAttempt | null;
  readonly quoteChangeAckRequired: boolean;
  readonly lastOrderFailure: OrderPlacementErrorSummary | null;
  readonly createdOrder: OrderPlacementResponse | null;
}

export function resolveOrderSubmissionState(
  input: ResolveOrderSubmissionStateInput,
): OrderSubmissionState {
  if (input.createdOrder !== null) {
    return "ORDER_CREATED";
  }
  if (input.isSubmitting) {
    return "SUBMITTING";
  }
  if (input.pendingAmbiguousAttempt !== null) {
    return "OUTCOME_UNKNOWN";
  }
  if (input.quoteChangeAckRequired) {
    return "QUOTE_CHANGED";
  }
  if (input.lastOrderFailure) {
    return input.lastOrderFailure.targetState;
  }
  if (input.readiness.status === "READY_FOR_ORDER_SUBMISSION") {
    return "READY";
  }
  if (
    input.readiness.status === "QUOTE_EXPIRED" ||
    input.readiness.status === "QUOTE_INVALIDATED"
  ) {
    return "REVALIDATION_REQUIRED";
  }
  return "IDLE";
}

export function canSubmitOrderPlacement(input: {
  readonly submissionState: OrderSubmissionState;
  readonly readiness: CheckoutReadinessState;
  readonly quoteChangeAckRequired: boolean;
  readonly pendingAmbiguousAttempt: LogicalOrderAttempt | null;
  readonly isSubmitting: boolean;
  readonly isCartMutating: boolean;
  readonly isQuotePending: boolean;
}): boolean {
  if (
    input.isSubmitting ||
    input.isCartMutating ||
    input.isQuotePending ||
    input.quoteChangeAckRequired ||
    input.pendingAmbiguousAttempt !== null
  ) {
    return false;
  }
  if (input.readiness.status !== "READY_FOR_ORDER_SUBMISSION" || !input.readiness.handoff) {
    return false;
  }
  return input.submissionState === "READY" || input.submissionState === "RECOVERABLE_ERROR";
}
