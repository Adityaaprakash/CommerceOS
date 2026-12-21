"use client";

import * as React from "react";
import Link from "next/link";
import { useRouter } from "next/navigation";
import { Alert, Badge, Button, Text, formatMinorCurrency } from "@commerceos/ui";
import { InMemoryCsrfManager } from "../../lib/cart/cart-session";
import {
  createBrowserCheckoutClient,
  type BrowserCheckoutClient,
} from "../../lib/checkout/checkout-client";
import {
  createPhase8E5PaymentHandoff,
  type OrderPlacementResponse,
} from "../../lib/checkout/checkout-contract";
import { classifyPaymentError, type PaymentErrorSummary } from "../../lib/checkout/checkout-errors";
import {
  buildPaymentCallbackUrl,
  type PaymentAttemptResponse,
  type PaymentLifecycleState,
  type PaymentVerificationResponse,
} from "../../lib/checkout/payment-contract";
import {
  acquirePaymentInitiationAttempt,
  type LogicalPaymentInitiationAttempt,
} from "../../lib/checkout/payment-idempotency";
import {
  isOrderConfirmedOrPaidStatus,
  isOrderTerminalFailedStatus,
} from "../../lib/checkout/payment-polling";
import {
  loadRazorpayCheckoutSdk,
  type RazorpayFailureEvent,
  type RazorpayInstance,
  type RazorpaySuccessPayload,
} from "../../lib/checkout/razorpay-sdk";

export interface CheckoutPrepaidPaymentPanelProps {
  readonly order: OrderPlacementResponse;
  readonly brandName: string;
  readonly cspNonce?: string;
  readonly initialFailureBanner?: boolean;
  readonly checkoutClientFactory?: () => BrowserCheckoutClient;
  readonly onOrderUpdated?: (order: OrderPlacementResponse) => void;
  readonly onPaymentVerified?: (verification: PaymentVerificationResponse) => void;
}

function readIntMinor(value: number | undefined): number {
  return typeof value === "number" && Number.isSafeInteger(value) ? Math.max(0, value) : 0;
}

const LIFECYCLE_BADGE_LABELS: Record<PaymentLifecycleState, string> = {
  READY_TO_PAY: "Ready to pay",
  LOADING_SDK: "Loading gateway",
  INITIATING_PAYMENT: "Initializing",
  MODAL_OPEN: "Checkout open",
  VERIFYING_PAYMENT: "Verifying payment",
  PAYMENT_PENDING_CONFIRMATION: "Confirmation in progress",
  PAYMENT_CONFIRMED: "Payment confirmed",
  MODAL_DISMISSED: "Window closed",
  PAYMENT_FAILED: "Payment incomplete",
  OUTCOME_UNKNOWN: "Status check needed",
  ORDER_TERMINAL: "Order closed",
};

function sanitizeGatewayErrorMessage(event: RazorpayFailureEvent): string {
  const rawDesc = event.error?.description?.trim();
  const rawReason = event.error?.reason?.trim();
  const candidate = rawDesc || rawReason || "";
  if (
    candidate.length === 0 ||
    candidate.length > 220 ||
    /secret|key_|signature/i.test(candidate)
  ) {
    return "The payment was not completed in the gateway window. Your order remains reserved so you can safely try again.";
  }
  return candidate;
}

export function CheckoutPrepaidPaymentPanel({
  order,
  brandName,
  cspNonce,
  initialFailureBanner = false,
  checkoutClientFactory,
  onOrderUpdated,
  onPaymentVerified,
}: CheckoutPrepaidPaymentPanelProps): React.JSX.Element {
  const router = useRouter();
  const checkoutClient = React.useMemo(
    () => (checkoutClientFactory ? checkoutClientFactory() : createBrowserCheckoutClient()),
    [checkoutClientFactory],
  );

  const csrfManagerRef = React.useRef<InMemoryCsrfManager | null>(null);
  const getCsrfManager = React.useCallback(() => {
    if (!csrfManagerRef.current) {
      csrfManagerRef.current = new InMemoryCsrfManager();
    }
    return csrfManagerRef.current;
  }, []);

  const [lifecycleState, setLifecycleState] = React.useState<PaymentLifecycleState>(() => {
    if (isOrderConfirmedOrPaidStatus(order.status)) {
      return "PAYMENT_CONFIRMED";
    }
    if (isOrderTerminalFailedStatus(order.status)) {
      return "ORDER_TERMINAL";
    }
    return initialFailureBanner ? "PAYMENT_FAILED" : "READY_TO_PAY";
  });
  const [activeAttempt, setActiveAttempt] = React.useState<PaymentAttemptResponse | null>(null);
  const [paymentError, setPaymentError] = React.useState<PaymentErrorSummary | null>(() =>
    initialFailureBanner
      ? {
          kind: "VERIFICATION_FAILED",
          status: 422,
          code: "PAYMENT_FAILED",
          message:
            "Your previous payment attempt did not complete. Retry payment below without creating another order.",
          retryable: true,
        }
      : null,
  );
  const [gatewayFailureDetail, setGatewayFailureDetail] = React.useState<string | null>(null);
  const [isRefreshingOrder, setIsRefreshingOrder] = React.useState(false);

  const operationLockRef = React.useRef(false);
  const modalOpenRef = React.useRef(false);
  const activeModalInstanceRef = React.useRef<RazorpayInstance | null>(null);
  const logicalPayAttemptRef = React.useRef<LogicalPaymentInitiationAttempt | null>(null);

  React.useEffect(() => {
    return () => {
      modalOpenRef.current = false;
      activeModalInstanceRef.current?.close?.();
      activeModalInstanceRef.current = null;
    };
  }, []);

  const orderId = order.orderId ?? "";
  const handoff = createPhase8E5PaymentHandoff(order);
  const grandTotalPaise = readIntMinor(order.grandTotalPaise);
  const isPayableOrder =
    order.paymentMethod === "PREPAID" && order.status === "PENDING_PAYMENT" && orderId.length > 0;

  const refreshAuthoritativeOrderStatus =
    React.useCallback(async (): Promise<OrderPlacementResponse | null> => {
      if (!orderId || isRefreshingOrder) {
        return null;
      }
      setIsRefreshingOrder(true);
      try {
        const updated = await checkoutClient.getOrderStatus(orderId);
        onOrderUpdated?.(updated);
        if (isOrderConfirmedOrPaidStatus(updated.status)) {
          setLifecycleState("PAYMENT_CONFIRMED");
          setPaymentError(null);
        } else if (isOrderTerminalFailedStatus(updated.status)) {
          setLifecycleState("ORDER_TERMINAL");
        }
        return updated;
      } catch (err) {
        setPaymentError(classifyPaymentError(err));
        return null;
      } finally {
        setIsRefreshingOrder(false);
      }
    }, [orderId, isRefreshingOrder, checkoutClient, onOrderUpdated]);

  const handleVerifiedSuccess = React.useCallback(
    async (attemptId: string, verified: PaymentVerificationResponse) => {
      onPaymentVerified?.(verified);

      const confirmedFlag =
        verified.paymentCaptured === true && verified.orderConfirmedByVerification === true;
      const statusParam =
        verified.state === "CAPTURED" && confirmedFlag
          ? "captured"
          : verified.state === "AUTHORIZED" || verified.state === "PENDING"
            ? "authorized"
            : "failed";

      if (verified.state === "CAPTURED" && confirmedFlag) {
        setLifecycleState("PAYMENT_CONFIRMED");
        await refreshAuthoritativeOrderStatus();
      } else if (verified.state === "AUTHORIZED" || verified.state === "PENDING") {
        setLifecycleState("PAYMENT_PENDING_CONFIRMATION");
      } else {
        setLifecycleState("PAYMENT_FAILED");
      }

      if (orderId) {
        router.push(
          `/checkout/confirmation?orderId=${encodeURIComponent(orderId)}&attemptId=${encodeURIComponent(attemptId)}&paymentStatus=${statusParam}`,
        );
      }
    },
    [onPaymentVerified, refreshAuthoritativeOrderStatus, orderId, router],
  );

  const startVerification = React.useCallback(
    async (attemptId: string, payload: RazorpaySuccessPayload) => {
      modalOpenRef.current = false;
      activeModalInstanceRef.current = null;
      setLifecycleState("VERIFYING_PAYMENT");
      setPaymentError(null);
      setGatewayFailureDetail(null);

      const csrfManager = getCsrfManager();
      try {
        let csrfToken = await csrfManager.getToken(checkoutClient);
        let verified: PaymentVerificationResponse;
        try {
          verified = await checkoutClient.verifyPayment(
            {
              attemptId,
              razorpayOrderId: payload.razorpay_order_id,
              razorpayPaymentId: payload.razorpay_payment_id,
              razorpaySignature: payload.razorpay_signature,
            },
            csrfToken,
          );
        } catch (err) {
          const initialCheck = classifyPaymentError(err);
          if (initialCheck.kind === "CSRF_INVALID") {
            csrfManager.reset();
            csrfToken = await csrfManager.getToken(checkoutClient, true);
            verified = await checkoutClient.verifyPayment(
              {
                attemptId,
                razorpayOrderId: payload.razorpay_order_id,
                razorpayPaymentId: payload.razorpay_payment_id,
                razorpaySignature: payload.razorpay_signature,
              },
              csrfToken,
            );
          } else {
            throw err;
          }
        }

        await handleVerifiedSuccess(attemptId, verified);
      } catch (err) {
        const classified = classifyPaymentError(err);
        setPaymentError(classified);
        if (classified.kind === "OUTCOME_UNKNOWN") {
          setLifecycleState("OUTCOME_UNKNOWN");
          await refreshAuthoritativeOrderStatus();
        } else {
          setLifecycleState("PAYMENT_FAILED");
        }
      } finally {
        operationLockRef.current = false;
      }
    },
    [getCsrfManager, checkoutClient, handleVerifiedSuccess, refreshAuthoritativeOrderStatus],
  );

  const handlePayWithRazorpay = React.useCallback(
    async (options: { readonly forceNewAttempt?: boolean } = {}) => {
      if (!isPayableOrder || operationLockRef.current || modalOpenRef.current) {
        return;
      }

      operationLockRef.current = true;
      setPaymentError(null);
      setGatewayFailureDetail(null);

      const csrfManager = getCsrfManager();
      const attemptTracker = acquirePaymentInitiationAttempt(
        logicalPayAttemptRef.current,
        orderId,
        { forceNewAttempt: options.forceNewAttempt },
      );
      logicalPayAttemptRef.current = attemptTracker;

      try {
        setLifecycleState("INITIATING_PAYMENT");
        let csrfToken = await csrfManager.getToken(checkoutClient);
        let initiated: PaymentAttemptResponse;
        try {
          initiated = await checkoutClient.initiatePaymentAttempt(
            orderId,
            csrfToken,
            attemptTracker.idempotencyKey,
            { checkoutChannel: "RAZORPAY_HOSTED" },
          );
        } catch (err) {
          const check = classifyPaymentError(err);
          if (check.kind === "CSRF_INVALID") {
            csrfManager.reset();
            csrfToken = await csrfManager.getToken(checkoutClient, true);
            initiated = await checkoutClient.initiatePaymentAttempt(
              orderId,
              csrfToken,
              attemptTracker.idempotencyKey,
              { checkoutChannel: "RAZORPAY_HOSTED" },
            );
          } else {
            throw err;
          }
        }

        setActiveAttempt(initiated);
        logicalPayAttemptRef.current = {
          ...attemptTracker,
          status:
            initiated.state === "FAILED" || initiated.state === "EXPIRED"
              ? "TERMINAL"
              : "ACTIVE_ATTEMPT",
          attemptId: initiated.attemptId ?? null,
        };

        if (initiated.state === "CAPTURED") {
          setLifecycleState("PAYMENT_CONFIRMED");
          operationLockRef.current = false;
          const updated = await refreshAuthoritativeOrderStatus();
          if (updated && isOrderConfirmedOrPaidStatus(updated.status) && initiated.attemptId) {
            router.push(
              `/checkout/confirmation?orderId=${encodeURIComponent(orderId)}&attemptId=${encodeURIComponent(initiated.attemptId)}&paymentStatus=captured`,
            );
          }
          return;
        }

        if (initiated.state === "AUTHORIZED") {
          setLifecycleState("PAYMENT_PENDING_CONFIRMATION");
          operationLockRef.current = false;
          if (initiated.attemptId) {
            router.push(
              `/checkout/confirmation?orderId=${encodeURIComponent(orderId)}&attemptId=${encodeURIComponent(initiated.attemptId)}&paymentStatus=authorized`,
            );
          }
          return;
        }

        if (
          !initiated.attemptId ||
          !initiated.publicKeyId ||
          !initiated.providerOrderId ||
          typeof initiated.expectedAmountPaise !== "number"
        ) {
          throw new Error("Payment attempt response is missing Razorpay checkout configuration.");
        }

        setLifecycleState("LOADING_SDK");
        const RazorpayCtor = await loadRazorpayCheckoutSdk({ cspNonce });

        const callbackUrl =
          typeof window !== "undefined"
            ? buildPaymentCallbackUrl(window.location.origin, initiated.attemptId)
            : undefined;

        const instance = new RazorpayCtor({
          key: initiated.publicKeyId,
          amount: initiated.expectedAmountPaise,
          currency: initiated.currency ?? "INR",
          order_id: initiated.providerOrderId,
          name: brandName,
          description: `Order ${order.orderNumber ?? orderId}`,
          ...(callbackUrl ? { callback_url: callbackUrl } : {}),
          retry: { enabled: true },
          modal: {
            escape: true,
            backdropclose: false,
            ondismiss: () => {
              modalOpenRef.current = false;
              operationLockRef.current = false;
              activeModalInstanceRef.current = null;
              setLifecycleState("MODAL_DISMISSED");
            },
          },
          handler: (response: RazorpaySuccessPayload) => {
            void startVerification(initiated.attemptId!, response);
          },
        });

        instance.on?.("payment.failed", (event: RazorpayFailureEvent) => {
          modalOpenRef.current = false;
          operationLockRef.current = false;
          activeModalInstanceRef.current = null;
          setGatewayFailureDetail(sanitizeGatewayErrorMessage(event));
          setLifecycleState("PAYMENT_FAILED");
          if (logicalPayAttemptRef.current) {
            logicalPayAttemptRef.current = {
              ...logicalPayAttemptRef.current,
              status: "TERMINAL",
            };
          }
        });

        modalOpenRef.current = true;
        activeModalInstanceRef.current = instance;
        setLifecycleState("MODAL_OPEN");
        instance.open();
      } catch (err) {
        modalOpenRef.current = false;
        operationLockRef.current = false;
        activeModalInstanceRef.current = null;
        const classified = classifyPaymentError(err);
        setPaymentError(classified);
        if (classified.kind === "OUTCOME_UNKNOWN" || classified.kind === "ATTEMPT_IN_PROGRESS") {
          logicalPayAttemptRef.current = {
            ...attemptTracker,
            status: "AMBIGUOUS",
          };
          setLifecycleState("OUTCOME_UNKNOWN");
          await refreshAuthoritativeOrderStatus();
        } else if (
          classified.kind === "ORDER_NOT_PAYABLE" ||
          classified.kind === "STOCK_OR_HOLD_EXPIRED"
        ) {
          setLifecycleState("ORDER_TERMINAL");
          await refreshAuthoritativeOrderStatus();
        } else {
          logicalPayAttemptRef.current = {
            ...attemptTracker,
            status: "TERMINAL",
          };
          setLifecycleState("PAYMENT_FAILED");
        }
      }
    },
    [
      isPayableOrder,
      getCsrfManager,
      orderId,
      checkoutClient,
      cspNonce,
      brandName,
      order.orderNumber,
      router,
      startVerification,
      refreshAuthoritativeOrderStatus,
    ],
  );

  const isBusy =
    lifecycleState === "LOADING_SDK" ||
    lifecycleState === "INITIATING_PAYMENT" ||
    lifecycleState === "MODAL_OPEN" ||
    lifecycleState === "VERIFYING_PAYMENT";

  const canRetry =
    isPayableOrder &&
    !isBusy &&
    lifecycleState !== "PAYMENT_CONFIRMED" &&
    lifecycleState !== "ORDER_TERMINAL";

  return (
    <div
      data-slot="phase8e5-payment-handoff"
      data-handoff-order-id={handoff?.orderId ?? orderId}
      data-handoff-total={handoff?.grandTotalMinor ?? grandTotalPaise}
      data-payment-lifecycle={lifecycleState}
      data-attempt-id={activeAttempt?.attemptId ?? ""}
      className="space-y-4"
    >
      <div className="flex flex-wrap items-center justify-between gap-2 rounded-[6px] border border-border bg-surface-subtle p-4">
        <div className="space-y-1">
          <div className="flex flex-wrap items-center gap-2">
            <Badge
              tone={
                lifecycleState === "PAYMENT_CONFIRMED"
                  ? "success"
                  : lifecycleState === "MODAL_DISMISSED" ||
                      lifecycleState === "OUTCOME_UNKNOWN" ||
                      lifecycleState === "PAYMENT_PENDING_CONFIRMATION"
                    ? "warning"
                    : lifecycleState === "PAYMENT_FAILED" || lifecycleState === "ORDER_TERMINAL"
                      ? "danger"
                      : "neutral"
              }
              data-slot="payment-lifecycle-badge"
            >
              {LIFECYCLE_BADGE_LABELS[lifecycleState]}
            </Badge>
            <Text className="text-sm font-medium text-ink">
              Amount due: {formatMinorCurrency(grandTotalPaise, "INR")}
            </Text>
          </div>
          {order.reservationExpiresAt && lifecycleState !== "PAYMENT_CONFIRMED" ? (
            <Text variant="muted" className="text-xs">
              Inventory hold active until{" "}
              {new Date(order.reservationExpiresAt).toLocaleTimeString("en-IN", {
                hour: "2-digit",
                minute: "2-digit",
              })}
              . Do not create a new order to retry payment.
            </Text>
          ) : null}
        </div>

        <div className="flex flex-wrap items-center gap-2">
          {isPayableOrder && canRetry ? (
            <Button
              type="button"
              variant="primary"
              size="md"
              disabled={isBusy}
              onClick={() => {
                void handlePayWithRazorpay({
                  forceNewAttempt: lifecycleState === "PAYMENT_FAILED",
                });
              }}
              data-slot="razorpay-pay-btn"
              className="min-h-11"
            >
              {lifecycleState === "MODAL_DISMISSED" || lifecycleState === "PAYMENT_FAILED"
                ? `Retry payment (${formatMinorCurrency(grandTotalPaise, "INR")})`
                : `Pay ${formatMinorCurrency(grandTotalPaise, "INR")} with Razorpay`}
            </Button>
          ) : isBusy ? (
            <Button
              type="button"
              variant="primary"
              size="md"
              disabled
              aria-busy="true"
              data-slot="razorpay-pay-btn"
              className="min-h-11"
            >
              {lifecycleState === "VERIFYING_PAYMENT"
                ? "Verifying payment…"
                : lifecycleState === "MODAL_OPEN"
                  ? "Payment window open…"
                  : "Opening Razorpay Checkout…"}
            </Button>
          ) : null}
        </div>
      </div>

      {lifecycleState === "MODAL_DISMISSED" ? (
        <Alert
          tone="warning"
          title="Payment window closed before completion"
          data-slot="razorpay-modal-dismissed-alert"
        >
          <p className="text-xs">
            No payment capture was completed because the Razorpay modal was dismissed. Your order{" "}
            <span className="font-mono">{order.orderNumber ?? orderId}</span> and stock hold remain
            preserved — click Retry payment above when ready.
          </p>
        </Alert>
      ) : null}

      {gatewayFailureDetail || paymentError ? (
        <Alert
          tone={lifecycleState === "OUTCOME_UNKNOWN" ? "warning" : "danger"}
          title={
            lifecycleState === "OUTCOME_UNKNOWN"
              ? "Payment gateway response needs status check"
              : "Payment attempt did not complete"
          }
          data-slot="razorpay-payment-error-alert"
        >
          <p className="text-xs">{gatewayFailureDetail ?? paymentError?.message}</p>
        </Alert>
      ) : null}

      {lifecycleState === "PAYMENT_PENDING_CONFIRMATION" && orderId ? (
        <Alert
          tone="info"
          title="We're confirming your payment"
          data-slot="razorpay-pending-confirmation-notice"
        >
          <p className="text-xs">
            Payment authorization was received. Bank confirmation may take a few moments — open the
            confirmation status monitor cleanly rather than paying again.
          </p>
          <div className="mt-2">
            <Button asChild variant="primary" size="sm">
              <Link
                href={`/checkout/confirmation?orderId=${encodeURIComponent(orderId)}&paymentStatus=authorized`}
                prefetch={false}
              >
                View confirmation status
              </Link>
            </Button>
          </div>
        </Alert>
      ) : null}
    </div>
  );
}
