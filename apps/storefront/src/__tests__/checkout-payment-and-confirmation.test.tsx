import { act, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import type { OrderPlacementResponse } from "@commerceos/api-client";
import { CheckoutConfirmationView } from "../components/checkout/CheckoutConfirmationView";
import { CheckoutPendingPaymentPoller } from "../components/checkout/CheckoutPendingPaymentPoller";
import { CheckoutPrepaidPaymentPanel } from "../components/checkout/CheckoutPrepaidPaymentPanel";
import { StorefrontApiError } from "../lib/api/errors";
import type { BrowserCheckoutClient } from "../lib/checkout/checkout-client";
import { type SsrOrderConfirmationResult } from "../lib/checkout/checkout-server";
import type {
  PaymentAttemptResponse,
  PaymentVerificationResponse,
} from "../lib/checkout/payment-contract";
import { acquirePaymentInitiationAttempt } from "../lib/checkout/payment-idempotency";
import {
  getNextPollDelayMs,
  isOrderConfirmedOrPaidStatus,
  isOrderTerminalFailedStatus,
  isTerminalOrderPaymentStatus,
} from "../lib/checkout/payment-polling";
import {
  loadRazorpayCheckoutSdk,
  RAZORPAY_CHECKOUT_SDK_URL,
  resetRazorpaySdkLoaderForTests,
  type RazorpayCheckoutOptions,
  type RazorpayFailureEvent,
} from "../lib/checkout/razorpay-sdk";

const routerPushMock = vi.fn();

vi.mock("next/navigation", () => ({
  useRouter: () => ({
    push: routerPushMock,
    replace: vi.fn(),
    refresh: vi.fn(),
    prefetch: vi.fn(),
    back: vi.fn(),
    forward: vi.fn(),
  }),
  usePathname: () => "/checkout/confirmation",
  useSearchParams: () => new URLSearchParams(),
  notFound: () => {
    throw new Error("NEXT_NOT_FOUND");
  },
}));

const ORDER_ID = "88888888-8888-4888-8888-888888888888";
const ATTEMPT_ID = "77777777-7777-4777-8777-777777777777";
const ATTEMPT_ID_2 = "77777777-7777-4777-8777-777777777778";

function makeOrder(overrides: Partial<OrderPlacementResponse> = {}): OrderPlacementResponse {
  return {
    orderId: ORDER_ID,
    orderNumber: "COS-2026-00081",
    ownershipType: "GUEST",
    status: "PENDING_PAYMENT",
    paymentMethod: "PREPAID",
    currency: "INR",
    subtotalPaise: 199900,
    discountPaise: 0,
    shippingPaise: 0,
    shippingDiscountPaise: 0,
    codFeePaise: 0,
    taxablePaise: 190381,
    cgstPaise: 4759,
    sgstPaise: 4760,
    utgstPaise: 0,
    igstPaise: 0,
    taxPaise: 9519,
    grandTotalPaise: 209419,
    idempotentReplay: false,
    guestAccessGranted: true,
    reservationExpiresAt: new Date(Date.now() + 900_000).toISOString(),
    items: [
      {
        itemId: "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
        variantId: "22222222-2222-4222-8222-000000000001",
        sku: "KR-ATKT-M",
        title: "Aero Training Knit Top",
        optionSignature: "SIZE:M",
        quantity: 1,
        lineTotalPaise: 199900,
        addons: [],
      },
    ],
    ...overrides,
  };
}

function makePaymentAttempt(
  overrides: Partial<PaymentAttemptResponse> = {},
): PaymentAttemptResponse {
  return {
    attemptId: ATTEMPT_ID,
    orderId: ORDER_ID,
    connectionRef: "conn-kitroom-live",
    attemptNumber: 1,
    localOperationKey: "cos-pay-op-1",
    provider: "RAZORPAY",
    mode: "LIVE",
    state: "CREATED",
    providerOrderId: "order_test_0001",
    publicKeyId: "rzp_live_kitroom_test",
    expectedAmountPaise: 209419,
    currency: "INR",
    signatureVerified: false,
    expiresAt: new Date(Date.now() + 900_000).toISOString(),
    reusedExistingAttempt: false,
    idempotentReplay: false,
    outcomeUncertainty: "NONE",
    ...overrides,
  };
}

function makeMockCheckoutClient(
  overrides: Partial<BrowserCheckoutClient> = {},
): BrowserCheckoutClient {
  return {
    basePath: "/api/bff",
    getCsrfToken: vi.fn(async () => ({ csrfToken: "csrf-pay-token" })),
    checkServiceability: vi.fn(),
    createQuote: vi.fn(),
    getAccountProfile: vi.fn(),
    listAccountAddresses: vi.fn(),
    createAccountAddress: vi.fn(),
    placeOrder: vi.fn(),
    getOrderStatus: vi.fn(async () => makeOrder()),
    initiatePaymentAttempt: vi.fn(async () => makePaymentAttempt()),
    verifyPayment: vi.fn(
      async (): Promise<PaymentVerificationResponse> => ({
        attemptId: ATTEMPT_ID,
        orderId: ORDER_ID,
        providerOrderId: "order_test_0001",
        providerPaymentId: "pay_test_0001",
        providerPaymentStatus: "captured",
        signatureVerified: true,
        state: "CAPTURED",
        paymentCaptured: true,
        orderConfirmedByVerification: true,
        expectedAmountPaise: 209419,
        currency: "INR",
        verifiedAt: new Date().toISOString(),
      }),
    ),
    ...overrides,
  };
}

describe("Phase 8E.5 Razorpay payment lifecycle & order confirmation", () => {
  afterEach(() => {
    resetRazorpaySdkLoaderForTests();
    delete window.Razorpay;
    document.querySelectorAll('script[data-cos-razorpay-sdk="true"]').forEach((el) => el.remove());
    routerPushMock.mockReset();
    vi.useRealTimers();
    vi.restoreAllMocks();
  });

  it("loads Razorpay SDK lazily with CSP nonce, deduplicates concurrent loads, and recovers after error", async () => {
    const appendSpy = vi.spyOn(document.head, "appendChild");

    const p1 = loadRazorpayCheckoutSdk({ cspNonce: "nonce-checkout-123" });
    const p2 = loadRazorpayCheckoutSdk({ cspNonce: "nonce-checkout-123" });
    expect(appendSpy).toHaveBeenCalledTimes(1);

    const script = document.querySelector<HTMLScriptElement>(
      'script[data-cos-razorpay-sdk="true"]',
    );
    expect(script).not.toBeNull();
    expect(script?.src).toBe(RAZORPAY_CHECKOUT_SDK_URL);
    expect(script?.getAttribute("nonce")).toBe("nonce-checkout-123");

    script?.dispatchEvent(new Event("error"));
    await expect(p1).rejects.toThrow(/Unable to load Razorpay Checkout SDK/);
    await expect(p2).rejects.toThrow(/Unable to load Razorpay Checkout SDK/);
    expect(document.querySelector('script[data-cos-razorpay-sdk="true"]')).toBeNull();

    class FakeRazorpay {
      open() {}
    }
    const p3 = loadRazorpayCheckoutSdk({ cspNonce: "nonce-checkout-456" });
    expect(appendSpy).toHaveBeenCalledTimes(2);
    const retryScript = document.querySelector<HTMLScriptElement>(
      'script[data-cos-razorpay-sdk="true"]',
    );
    window.Razorpay = FakeRazorpay as unknown as typeof window.Razorpay;
    retryScript?.dispatchEvent(new Event("load"));
    const loadedCtor = await p3;
    expect(loadedCtor).toBe(FakeRazorpay);
  });

  it("allocates distinct cos-pay idempotency keys, preserves on ambiguous retry, and rotates on forceNewAttempt", () => {
    const first = acquirePaymentInitiationAttempt(null, ORDER_ID);
    expect(first.idempotencyKey).toMatch(/^cos-pay-/);

    const sameActive = acquirePaymentInitiationAttempt({ ...first, status: "AMBIGUOUS" }, ORDER_ID);
    expect(sameActive.idempotencyKey).toBe(first.idempotencyKey);

    const sameRetry = acquirePaymentInitiationAttempt(first, ORDER_ID);
    expect(sameRetry.idempotencyKey).toBe(first.idempotencyKey);

    const rotated = acquirePaymentInitiationAttempt(first, ORDER_ID, { forceNewAttempt: true });
    expect(rotated.idempotencyKey).toMatch(/^cos-pay-/);
    expect(rotated.idempotencyKey).not.toBe(first.idempotencyKey);
  });

  it("computes bounded backoff schedule, Retry-After overrides, and status predicates", () => {
    expect(getNextPollDelayMs(0)).toBe(2000);
    expect(getNextPollDelayMs(1)).toBe(3000);
    expect(getNextPollDelayMs(2)).toBe(5000);
    expect(getNextPollDelayMs(3)).toBe(8000);
    expect(getNextPollDelayMs(4)).toBe(10000);
    expect(getNextPollDelayMs(9)).toBe(10000);
    expect(getNextPollDelayMs(0, 0.2)).toBe(1000);
    expect(getNextPollDelayMs(0, 6)).toBe(6000);
    expect(getNextPollDelayMs(0, 90)).toBe(30000);

    expect(isTerminalOrderPaymentStatus("CONFIRMED")).toBe(true);
    expect(isTerminalOrderPaymentStatus("EXPIRED")).toBe(true);
    expect(isTerminalOrderPaymentStatus("PENDING_PAYMENT")).toBe(false);
    expect(isOrderConfirmedOrPaidStatus("CONFIRMED")).toBe(true);
    expect(isOrderTerminalFailedStatus("CANCELLED")).toBe(true);
  });

  it("fences duplicate clicks on Pay with Razorpay, handles modal dismissal without false failure, and retries without creating another order", async () => {
    let lastOptions: RazorpayCheckoutOptions | null = null;
    const openMock = vi.fn();
    let failedListener: ((payload: RazorpayFailureEvent) => void) | null = null;

    class MockRazorpay {
      constructor(opts: RazorpayCheckoutOptions) {
        lastOptions = opts;
      }
      open() {
        openMock();
      }
      on(event: "payment.failed", cb: (payload: RazorpayFailureEvent) => void) {
        if (event === "payment.failed") {
          failedListener = cb;
        }
      }
    }
    window.Razorpay = MockRazorpay as unknown as typeof window.Razorpay;

    let initiateCount = 0;
    const client = makeMockCheckoutClient({
      initiatePaymentAttempt: vi.fn(async (_orderId, _csrf, idemKey) => {
        initiateCount += 1;
        return makePaymentAttempt({
          attemptId: initiateCount === 1 ? ATTEMPT_ID : ATTEMPT_ID_2,
          attemptNumber: initiateCount,
          providerOrderId: `order_test_000${initiateCount}`,
          idempotentReplay: Boolean(idemKey && initiateCount === 1),
        });
      }),
    });

    render(
      <CheckoutPrepaidPaymentPanel
        order={makeOrder()}
        brandName="Kitroom Athletic"
        checkoutClientFactory={() => client}
      />,
    );

    const payBtn = screen.getByRole("button", { name: /Pay .* with Razorpay/i });
    fireEvent.click(payBtn);
    fireEvent.click(payBtn);

    await waitFor(() => expect(openMock).toHaveBeenCalledTimes(1));
    expect(client.initiatePaymentAttempt).toHaveBeenCalledTimes(1);
    expect(lastOptions).not.toBeNull();
    expect(lastOptions!.key).toBe("rzp_live_kitroom_test");
    expect(lastOptions!.amount).toBe(209419);
    expect(lastOptions!.order_id).toBe("order_test_0001");
    expect(lastOptions!.callback_url).toMatch(
      new RegExp(`/api/v1/payments/callback/${ATTEMPT_ID}$`),
    );

    act(() => {
      lastOptions?.modal?.ondismiss?.();
    });
    expect(screen.getByText(/Payment window closed before completion/i)).toBeInTheDocument();

    fireEvent.click(screen.getByRole("button", { name: /Retry payment/i }));
    await waitFor(() => expect(openMock).toHaveBeenCalledTimes(2));

    act(() => {
      failedListener?.({
        error: { description: "leaked razorpay_signature or key_secret string" },
      });
    });
    expect(screen.getByText(/Payment attempt did not complete/i)).toBeInTheDocument();
    expect(screen.queryByText(/key_secret/i)).not.toBeInTheDocument();
    expect(client.placeOrder).not.toHaveBeenCalled();
  });

  it("verifies Razorpay payment capture, refreshes order, and redirects to /checkout/confirmation?paymentStatus=captured", async () => {
    let capturedOptions: RazorpayCheckoutOptions | null = null;
    class MockRazorpay {
      constructor(opts: RazorpayCheckoutOptions) {
        capturedOptions = opts;
      }
      open() {}
      on() {}
    }
    window.Razorpay = MockRazorpay as unknown as typeof window.Razorpay;

    const confirmedOrder = makeOrder({ status: "CONFIRMED" });
    const client = makeMockCheckoutClient({
      getOrderStatus: vi.fn(async () => confirmedOrder),
    });
    const onOrderUpdated = vi.fn();

    render(
      <CheckoutPrepaidPaymentPanel
        order={makeOrder()}
        brandName="Kitroom Athletic"
        checkoutClientFactory={() => client}
        onOrderUpdated={onOrderUpdated}
      />,
    );

    fireEvent.click(screen.getByRole("button", { name: /Pay .* with Razorpay/i }));
    await waitFor(() => expect(capturedOptions).not.toBeNull());

    await act(async () => {
      capturedOptions!.handler({
        razorpay_order_id: "order_test_0001",
        razorpay_payment_id: "pay_test_0001",
        razorpay_signature: "a".repeat(64),
      });
    });

    await waitFor(() =>
      expect(client.verifyPayment).toHaveBeenCalledWith(
        {
          attemptId: ATTEMPT_ID,
          razorpayOrderId: "order_test_0001",
          razorpayPaymentId: "pay_test_0001",
          razorpaySignature: "a".repeat(64),
        },
        "csrf-pay-token",
      ),
    );
    expect(onOrderUpdated).toHaveBeenCalledWith(confirmedOrder);
    expect(routerPushMock).toHaveBeenCalledWith(
      `/checkout/confirmation?orderId=${ORDER_ID}&attemptId=${ATTEMPT_ID}&paymentStatus=captured`,
    );
  });

  it("routes AUTHORIZED (pending UPI) verification to PAYMENT_PENDING_CONFIRMATION without claiming payment capture", async () => {
    let capturedOptions: RazorpayCheckoutOptions | null = null;
    class MockRazorpay {
      constructor(opts: RazorpayCheckoutOptions) {
        capturedOptions = opts;
      }
      open() {}
      on() {}
    }
    window.Razorpay = MockRazorpay as unknown as typeof window.Razorpay;

    const client = makeMockCheckoutClient({
      verifyPayment: vi.fn(async () => ({
        attemptId: ATTEMPT_ID,
        orderId: ORDER_ID,
        providerOrderId: "order_test_0001",
        providerPaymentId: "pay_upi_pending",
        providerPaymentStatus: "authorized",
        signatureVerified: true,
        state: "AUTHORIZED" as const,
        paymentCaptured: false,
        orderConfirmedByVerification: false,
        expectedAmountPaise: 209419,
        currency: "INR",
        verifiedAt: new Date().toISOString(),
      })),
    });

    render(
      <CheckoutPrepaidPaymentPanel
        order={makeOrder()}
        brandName="Loomcraft Studio"
        checkoutClientFactory={() => client}
      />,
    );

    fireEvent.click(screen.getByRole("button", { name: /Pay .* with Razorpay/i }));
    await waitFor(() => expect(capturedOptions).not.toBeNull());

    await act(async () => {
      capturedOptions!.handler({
        razorpay_order_id: "order_test_0001",
        razorpay_payment_id: "pay_upi_pending",
        razorpay_signature: "b".repeat(64),
      });
    });

    await waitFor(() =>
      expect(routerPushMock).toHaveBeenCalledWith(
        `/checkout/confirmation?orderId=${ORDER_ID}&attemptId=${ATTEMPT_ID}&paymentStatus=authorized`,
      ),
    );
    expect(screen.getByText(/We're confirming your payment/i)).toBeInTheDocument();
  });

  it("preserves identical idempotency key on ambiguous initiation error and exposes safe recovery", async () => {
    const keys: string[] = [];
    const client = makeMockCheckoutClient({
      initiatePaymentAttempt: vi.fn(async (_orderId, _csrf, idemKey) => {
        if (idemKey) {
          keys.push(idemKey);
        }
        throw new StorefrontApiError({
          category: "TIMEOUT",
          status: 504,
          code: "UPSTREAM_TIMEOUT",
          title: "Gateway timeout",
          detail: "Gateway request timed out.",
          violations: [],
          retryable: true,
        });
      }),
    });

    render(
      <CheckoutPrepaidPaymentPanel
        order={makeOrder()}
        brandName="Kitroom Athletic"
        checkoutClientFactory={() => client}
      />,
    );

    fireEvent.click(screen.getByRole("button", { name: /Pay .* with Razorpay/i }));
    await waitFor(() =>
      expect(screen.getByText(/Payment gateway response needs status check/i)).toBeInTheDocument(),
    );

    fireEvent.click(screen.getByRole("button", { name: /Pay .* with Razorpay/i }));
    await waitFor(() => expect(keys).toHaveLength(2));
    expect(keys[0]).toBe(keys[1]);
    expect(keys[0]).toMatch(/^cos-pay-/);
  });

  it("never renders pay button for COD or CONFIRMED/EXPIRED orders", () => {
    const client = makeMockCheckoutClient();
    const { rerender } = render(
      <CheckoutPrepaidPaymentPanel
        order={makeOrder({ paymentMethod: "COD", status: "CONFIRMED", codCollectionStatus: "DUE" })}
        brandName="Kitroom"
        checkoutClientFactory={() => client}
      />,
    );
    expect(screen.queryByRole("button", { name: /Pay .* Razorpay/i })).toBeNull();

    rerender(
      <CheckoutPrepaidPaymentPanel
        order={makeOrder({ paymentMethod: "PREPAID", status: "EXPIRED" })}
        brandName="Kitroom"
        checkoutClientFactory={() => client}
      />,
    );
    expect(screen.queryByRole("button", { name: /Pay .* Razorpay/i })).toBeNull();
  });

  it("polls pending UPI payment and stops automatically upon CONFIRMED transition", async () => {
    vi.useFakeTimers();
    let pollCalls = 0;
    const confirmedOrder = makeOrder({ status: "CONFIRMED" });
    const client = makeMockCheckoutClient({
      getOrderStatus: vi.fn(async () => {
        pollCalls += 1;
        return pollCalls >= 2 ? confirmedOrder : makeOrder({ status: "PENDING_PAYMENT" });
      }),
    });
    const onOrderUpdated = vi.fn();

    render(
      <CheckoutPendingPaymentPoller
        order={makeOrder({ status: "PENDING_PAYMENT" })}
        maxDurationMs={15_000}
        pollDelayOverrideMs={500}
        checkoutClientFactory={() => client}
        onOrderUpdated={onOrderUpdated}
      />,
    );

    expect(screen.getByText(/We're confirming your payment/i)).toBeInTheDocument();

    await act(async () => {
      await vi.advanceTimersByTimeAsync(500);
    });
    expect(pollCalls).toBe(1);
    expect(onOrderUpdated).toHaveBeenLastCalledWith(
      expect.objectContaining({ status: "PENDING_PAYMENT" }),
    );

    await act(async () => {
      await vi.advanceTimersByTimeAsync(500);
    });
    expect(pollCalls).toBe(2);
    expect(onOrderUpdated).toHaveBeenLastCalledWith(confirmedOrder);
  });

  it("retains non-failed unresolved state when pending polling window expires", async () => {
    vi.useFakeTimers();
    const client = makeMockCheckoutClient({
      getOrderStatus: vi.fn(async () => makeOrder({ status: "PENDING_PAYMENT" })),
    });

    render(
      <CheckoutPendingPaymentPoller
        order={makeOrder({ status: "PENDING_PAYMENT" })}
        maxDurationMs={1_000}
        pollDelayOverrideMs={400}
        checkoutClientFactory={() => client}
        onOrderUpdated={vi.fn()}
        onShowRetryPayment={vi.fn()}
      />,
    );

    await act(async () => {
      await vi.advanceTimersByTimeAsync(1_200);
    });

    expect(screen.getByText(/Payment confirmation is still in progress/i)).toBeInTheDocument();
    expect(screen.getByText(/avoid paying twice/i)).toBeInTheDocument();
    expect(screen.queryByText(/Payment captured & verified/i)).toBeNull();
    expect(
      screen.getByRole("button", { name: /Continue waiting automatically/i }),
    ).toBeInTheDocument();
    expect(screen.getByRole("button", { name: /Check or resume payment/i })).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: /Retry payment method/i })).toBeNull();
  });

  it("ignores forged paymentStatus=captured URL param when server order status is still PENDING_PAYMENT", () => {
    render(
      <CheckoutConfirmationView
        brandName="Kitroom Athletic"
        initialResult={{
          status: "AUTHORIZED",
          order: makeOrder({ paymentMethod: "PREPAID", status: "PENDING_PAYMENT" }),
        }}
        paymentStatusParam="captured"
        checkoutClientFactory={() => makeMockCheckoutClient()}
      />,
    );

    expect(screen.getByText(/Payment incomplete for this order/i)).toBeInTheDocument();
    expect(screen.queryByText(/Payment captured & verified/i)).toBeNull();
    expect(screen.queryByText(/Order and payment confirmed/i)).toBeNull();
  });

  it("renders all 6 CheckoutConfirmationView outcome presentations accurately without revealing unauthorized data", () => {
    const scenarios: Array<{
      name: string;
      result: SsrOrderConfirmationResult;
      param?: "captured" | "authorized" | "failed" | null;
      expectedText: RegExp;
    }> = [
      {
        name: "COD accepted",
        result: {
          status: "AUTHORIZED",
          order: makeOrder({
            paymentMethod: "COD",
            status: "CONFIRMED",
            codCollectionStatus: "DUE",
            codFeePaise: 4900,
          }),
        },
        expectedText: /Cash on Delivery order confirmed/i,
      },
      {
        name: "Prepaid confirmed",
        result: {
          status: "AUTHORIZED",
          order: makeOrder({ paymentMethod: "PREPAID", status: "CONFIRMED" }),
        },
        param: "captured",
        expectedText: /Payment captured & verified/i,
      },
      {
        name: "Payment pending polling",
        result: {
          status: "AUTHORIZED",
          order: makeOrder({ paymentMethod: "PREPAID", status: "PENDING_PAYMENT" }),
        },
        param: "authorized",
        expectedText: /We're confirming your payment/i,
      },
      {
        name: "Recoverable payment failure",
        result: {
          status: "AUTHORIZED",
          order: makeOrder({ paymentMethod: "PREPAID", status: "PENDING_PAYMENT" }),
        },
        param: "failed",
        expectedText: /Your previous payment attempt did not complete/i,
      },
      {
        name: "Expired terminal order",
        result: {
          status: "AUTHORIZED",
          order: makeOrder({ paymentMethod: "PREPAID", status: "EXPIRED" }),
        },
        expectedText: /Order payment window expired/i,
      },
      {
        name: "Unauthorized/cross-session rejection",
        result: { status: "NOT_FOUND_OR_FORBIDDEN" },
        expectedText: /Order confirmation unavailable/i,
      },
    ];

    for (const s of scenarios) {
      const { unmount } = render(
        <CheckoutConfirmationView
          brandName="Kitroom Athletic"
          initialResult={s.result}
          paymentStatusParam={s.param ?? null}
          checkoutClientFactory={() => makeMockCheckoutClient()}
        />,
      );
      expect(screen.getByText(s.expectedText)).toBeInTheDocument();
      if (s.result.status === "NOT_FOUND_OR_FORBIDDEN") {
        expect(screen.queryByText(/COS-2026-00081/)).toBeNull();
      }
      unmount();
    }
  });
});
