"use client";

import * as React from "react";
import { Alert, Button, Text } from "@commerceos/ui";
import {
  createBrowserCheckoutClient,
  type BrowserCheckoutClient,
} from "../../lib/checkout/checkout-client";
import type { OrderPlacementResponse } from "../../lib/checkout/checkout-contract";
import { classifyPaymentError } from "../../lib/checkout/checkout-errors";
import {
  DEFAULT_PAYMENT_POLL_MAX_DURATION_MS,
  getNextPollDelayMs,
  isTerminalOrderPaymentStatus,
} from "../../lib/checkout/payment-polling";

export interface CheckoutPendingPaymentPollerProps {
  readonly order: OrderPlacementResponse;
  readonly maxDurationMs?: number;
  readonly pollDelayOverrideMs?: number;
  readonly checkoutClientFactory?: () => BrowserCheckoutClient;
  readonly onOrderUpdated: (order: OrderPlacementResponse) => void;
  readonly onShowRetryPayment?: () => void;
}

export function CheckoutPendingPaymentPoller({
  order,
  maxDurationMs = DEFAULT_PAYMENT_POLL_MAX_DURATION_MS,
  pollDelayOverrideMs,
  checkoutClientFactory,
  onOrderUpdated,
  onShowRetryPayment,
}: CheckoutPendingPaymentPollerProps): React.JSX.Element {
  const checkoutClient = React.useMemo(
    () => (checkoutClientFactory ? checkoutClientFactory() : createBrowserCheckoutClient()),
    [checkoutClientFactory],
  );

  const [pollEpoch, setPollEpoch] = React.useState(0);
  const [isChecking, setIsChecking] = React.useState(false);
  const [timedOut, setTimedOut] = React.useState(false);
  const [isOffline, setIsOffline] = React.useState(() =>
    typeof navigator !== "undefined" ? !navigator.onLine : false,
  );
  const [lastCheckError, setLastCheckError] = React.useState<string | null>(null);

  const seqRef = React.useRef(0);
  const orderId = order.orderId ?? "";
  const isStillPending = order.status === "PENDING_PAYMENT";

  const checkStatusOnce = React.useCallback(
    async (
      externalSignal?: AbortSignal,
    ): Promise<{ retryAfterSeconds?: number; stopped: boolean }> => {
      if (!orderId) {
        return { stopped: true };
      }
      const seq = ++seqRef.current;
      setIsChecking(true);
      setLastCheckError(null);
      try {
        const latest = await checkoutClient.getOrderStatus(orderId, externalSignal);
        if (seq !== seqRef.current) {
          return { stopped: true };
        }
        onOrderUpdated(latest);
        return { stopped: isTerminalOrderPaymentStatus(latest.status) };
      } catch (err) {
        if (externalSignal?.aborted || seq !== seqRef.current) {
          return { stopped: true };
        }
        const classified = classifyPaymentError(err);
        if (classified.status === 401 || classified.status === 403 || classified.status === 404) {
          setLastCheckError(classified.message);
          return { stopped: true };
        }
        setLastCheckError(classified.message);
        return {
          stopped: false,
          retryAfterSeconds: classified.retryAfterSeconds,
        };
      } finally {
        if (seq === seqRef.current) {
          setIsChecking(false);
        }
      }
    },
    [orderId, checkoutClient, onOrderUpdated],
  );

  React.useEffect(() => {
    const onOnline = () => {
      setIsOffline(false);
      setTimedOut(false);
      setPollEpoch((n) => n + 1);
    };
    const onOffline = () => {
      setIsOffline(true);
    };
    window.addEventListener("online", onOnline);
    window.addEventListener("offline", onOffline);
    return () => {
      window.removeEventListener("online", onOnline);
      window.removeEventListener("offline", onOffline);
    };
  }, []);

  React.useEffect(() => {
    if (!orderId || !isStillPending || timedOut || isOffline) {
      return;
    }

    let cancelled = false;
    let timerId: ReturnType<typeof setTimeout> | null = null;
    const activeAbort = new AbortController();
    const deadlineMs = Date.now() + maxDurationMs;
    let attemptIndex = 0;

    const scheduleNext = (delayMs: number) => {
      if (cancelled) {
        return;
      }
      if (Date.now() >= deadlineMs) {
        setTimedOut(true);
        return;
      }
      const boundedDelay = Math.min(delayMs, Math.max(250, deadlineMs - Date.now()));
      timerId = setTimeout(() => {
        void runLoop();
      }, boundedDelay);
    };

    const runLoop = async () => {
      if (cancelled) {
        return;
      }
      if (typeof document !== "undefined" && document.visibilityState === "hidden") {
        scheduleNext(3_000);
        return;
      }
      if (Date.now() >= deadlineMs) {
        setTimedOut(true);
        return;
      }

      const outcome = await checkStatusOnce(activeAbort.signal);
      if (cancelled || outcome.stopped) {
        return;
      }
      if (Date.now() >= deadlineMs) {
        setTimedOut(true);
        return;
      }

      const nextDelay =
        pollDelayOverrideMs !== undefined && outcome.retryAfterSeconds === undefined
          ? pollDelayOverrideMs
          : getNextPollDelayMs(attemptIndex, outcome.retryAfterSeconds);
      attemptIndex += 1;
      scheduleNext(nextDelay);
    };

    const onVisibilityChange = () => {
      if (document.visibilityState === "visible" && !cancelled && !timedOut) {
        if (timerId) {
          clearTimeout(timerId);
          timerId = null;
        }
        void runLoop();
      }
    };

    document.addEventListener("visibilitychange", onVisibilityChange);
    const initialDelay = pollDelayOverrideMs ?? getNextPollDelayMs(0);
    scheduleNext(initialDelay);

    return () => {
      cancelled = true;
      activeAbort.abort();
      if (timerId) {
        clearTimeout(timerId);
      }
      document.removeEventListener("visibilitychange", onVisibilityChange);
    };
  }, [
    orderId,
    isStillPending,
    timedOut,
    isOffline,
    maxDurationMs,
    pollDelayOverrideMs,
    pollEpoch,
    checkStatusOnce,
  ]);

  if (!isStillPending) {
    return <></>;
  }

  return (
    <div className="space-y-3" data-slot="checkout-pending-payment-poller">
      <Alert
        tone={timedOut ? "warning" : "info"}
        title={
          timedOut ? "Payment confirmation is still in progress" : "We're confirming your payment"
        }
      >
        <div className="space-y-2 text-xs">
          {timedOut ? (
            <p>
              We have not received final confirmation from your bank or UPI provider yet. Your
              payment has <span className="font-semibold">not</span> failed — avoid paying twice if
              funds were already debited, and check status again below.
            </p>
          ) : (
            <p>
              UPI and bank confirmations can take a few seconds. Please keep this page open and do
              not initiate another payment while we check with our server automatically.
            </p>
          )}
          {isOffline ? (
            <Text className="text-xs font-medium text-warning">
              You appear offline. Automatic confirmation checks will resume when connectivity
              returns.
            </Text>
          ) : null}
          {lastCheckError ? <Text className="text-xs text-ink-muted">{lastCheckError}</Text> : null}
          <div className="flex flex-wrap gap-2 pt-1">
            <Button
              type="button"
              variant="primary"
              size="sm"
              disabled={isChecking}
              onClick={() => {
                void checkStatusOnce();
              }}
              data-slot="manual-refresh-payment-status-btn"
            >
              {isChecking ? "Checking payment status…" : "Check payment status now"}
            </Button>
            {timedOut ? (
              <Button
                type="button"
                variant="outline"
                size="sm"
                onClick={() => {
                  setTimedOut(false);
                  setPollEpoch((n) => n + 1);
                }}
                data-slot="resume-payment-polling-btn"
              >
                Continue waiting automatically
              </Button>
            ) : null}
            {timedOut && onShowRetryPayment ? (
              <Button
                type="button"
                variant="outline"
                size="sm"
                onClick={onShowRetryPayment}
                data-slot="switch-to-retry-payment-btn"
              >
                Check or resume payment
              </Button>
            ) : null}
          </div>
        </div>
      </Alert>
    </div>
  );
}
