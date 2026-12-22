import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import type {
  CartResponse,
  CheckoutQuoteResponse,
  OrderPlacementResponse,
} from "@commerceos/api-client";
import { ShopperSessionProvider } from "../components/auth/ShopperSessionProvider";
import { CartProvider } from "../components/cart/CartProvider";
import { CheckoutPageView } from "../components/checkout/CheckoutPageView";
import { StorefrontApiError } from "../lib/api/errors";
import type { BrowserCartClient } from "../lib/cart/cart-client";
import { adaptCartResponse } from "../lib/cart/cart-contract";
import type { BrowserCheckoutClient } from "../lib/checkout/checkout-client";
import { createPhase8E5PaymentHandoff } from "../lib/checkout/checkout-contract";
import { classifyOrderPlacementError } from "../lib/checkout/checkout-errors";
import {
  acquireOrderPlacementAttempt,
  computeOrderAttemptSignature,
  resolveOrderSubmissionState,
} from "../lib/checkout/order-placement";
import type { CheckoutReadinessState } from "../lib/checkout/checkout-readiness";

function makeCart(overrides: Partial<CartResponse> = {}): CartResponse {
  return {
    cartId: "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
    guestCart: true,
    status: "ACTIVE",
    version: 3,
    totalUnits: 1,
    items: [
      {
        itemId: "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
        productId: "33333333-3333-4333-8333-000000000001",
        productTitle: "Aero Training Knit Top",
        productSlug: "aero-training-knit-top",
        variantId: "22222222-2222-4222-8222-000000000001",
        sku: "KR-ATKT-M",
        optionSignature: "SIZE:M",
        quantity: 1,
        configurationHash: "sha256:plain",
        selections: [],
        baseUnitPrice: { amountMinor: 199900, currency: "INR" },
        addonUnitDelta: { amountMinor: 0, currency: "INR" },
        configuredUnitPrice: { amountMinor: 199900, currency: "INR" },
        lineSubtotal: { amountMinor: 199900, currency: "INR" },
        lineDiscount: { amountMinor: 0, currency: "INR" },
        estimatedLineTax: { amountMinor: 0, currency: "INR" },
        estimatedLineTotal: { amountMinor: 199900, currency: "INR" },
        available: true,
        availableQuantity: 8,
        version: 1,
      },
    ],
    merchandiseSubtotal: { amountMinor: 199900, currency: "INR" },
    discountTotal: { amountMinor: 0, currency: "INR" },
    estimatedTaxTotal: { amountMinor: 0, currency: "INR" },
    estimatedGrandTotal: { amountMinor: 199900, currency: "INR" },
    warnings: [],
    ...overrides,
  };
}

function makeQuote(overrides: Partial<CheckoutQuoteResponse> = {}): CheckoutQuoteResponse {
  return {
    quoteId: "99999999-9999-4999-8999-999999999999",
    cartId: "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
    cartVersion: 3,
    guestCart: true,
    paymentMethod: "COD",
    currency: "INR",
    items: [],
    deliveryAddress: {
      recipientName: "Aarav Sharma",
      phone: "9876543210",
      line1: "42 Indiranagar 100ft Rd",
      city: "Bengaluru",
      stateCode: "KA",
      postalCode: "560001",
      country: "IN",
    },
    merchandiseSubtotal: { amountMinor: 199900, currency: "INR" },
    merchandiseDiscount: { amountMinor: 0, currency: "INR" },
    merchandisePayable: { amountMinor: 199900, currency: "INR" },
    shippingBeforeDiscount: { amountMinor: 6000, currency: "INR" },
    shippingDiscount: { amountMinor: 0, currency: "INR" },
    shippingPayable: { amountMinor: 6000, currency: "INR" },
    codFee: { amountMinor: 5000, currency: "INR" },
    codPayable: { amountMinor: 5000, currency: "INR" },
    totalTaxableAmount: { amountMinor: 188305, currency: "INR" },
    gstBreakdown: {
      cgst: { amountMinor: 11297, currency: "INR" },
      sgst: { amountMinor: 11298, currency: "INR" },
      utgst: { amountMinor: 0, currency: "INR" },
      igst: { amountMinor: 0, currency: "INR" },
      totalGst: { amountMinor: 22595, currency: "INR" },
      gstRegistrationType: "REGULAR",
      taxInclusivePricing: true,
      supplyType: "INTRA_STATE",
    },
    totalGst: { amountMinor: 22595, currency: "INR" },
    grandTotalPayable: { amountMinor: 210900, currency: "INR" },
    createdAt: new Date(Date.now() - 10_000).toISOString(),
    expiresAt: new Date(Date.now() + 9 * 60_000).toISOString(),
    ...overrides,
  };
}

function makeOrderResponse(
  overrides: Partial<OrderPlacementResponse> = {},
): OrderPlacementResponse {
  return {
    orderId: "11111111-1111-4111-8111-111111111111",
    orderNumber: "ORD-2026-00001",
    status: "CONFIRMED",
    paymentMethod: "COD",
    ownershipType: "GUEST",
    currency: "INR",
    subtotalPaise: 199900,
    discountPaise: 0,
    shippingPaise: 6000,
    shippingDiscountPaise: 0,
    codFeePaise: 5000,
    taxablePaise: 188305,
    cgstPaise: 11297,
    sgstPaise: 11298,
    utgstPaise: 0,
    igstPaise: 0,
    taxPaise: 22595,
    grandTotalPaise: 210900,
    codCollectionStatus: "DUE",
    idempotentReplay: false,
    guestAccessGranted: true,
    placedAt: "2026-12-21T10:00:00Z",
    items: [
      {
        itemId: "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
        title: "Aero Training Knit Top",
        sku: "KR-ATKT-M",
        optionSignature: "SIZE:M",
        quantity: 1,
        lineTotalPaise: 199900,
      },
    ],
    ...overrides,
  };
}

function renderGuestCheckout(options: {
  cart?: CartResponse;
  refreshedCartAfterOrder?: CartResponse;
  quoteFn: BrowserCheckoutClient["createQuote"];
  placeOrderFn: BrowserCheckoutClient["placeOrder"];
  getOrderStatusFn?: BrowserCheckoutClient["getOrderStatus"];
}) {
  const initialDto = options.cart ?? makeCart();
  const convertedDto =
    options.refreshedCartAfterOrder ??
    makeCart({ status: "EMPTY", items: [], totalUnits: 0, version: 4 });
  let placed = false;

  const cartClient: BrowserCartClient = {
    basePath: "/api",
    getCart: vi.fn(async () => (placed ? convertedDto : initialDto)),
    getCsrfToken: vi.fn(async () => ({ csrfToken: "csrf_123" })),
    addItem: vi.fn(async () => initialDto),
    updateItemQuantity: vi.fn(async () => initialDto),
    removeItem: vi.fn(async () => initialDto),
    applyCoupon: vi.fn(async () => initialDto),
    removeCoupon: vi.fn(async () => initialDto),
    clearCart: vi.fn(async () => convertedDto),
    mergeGuestCart: vi.fn(async () => initialDto),
  };

  const wrappedPlaceOrder: BrowserCheckoutClient["placeOrder"] = vi.fn(
    async (payload, csrfToken, idempotencyKey, signal) => {
      const result = await options.placeOrderFn(payload, csrfToken, idempotencyKey, signal);
      placed = true;
      return result;
    },
  );

  const checkoutClient: BrowserCheckoutClient = {
    basePath: "/api",
    getCsrfToken: vi.fn(async () => ({ csrfToken: "csrf_123" })),
    checkServiceability: vi.fn(async (postalCode: string) => ({
      postalCode,
      serviceable: true,
      codAvailable: true,
    })),
    createQuote: options.quoteFn,
    getAccountProfile: vi.fn(async () => ({})),
    listAccountAddresses: vi.fn(async () => ({ items: [] })),
    createAccountAddress: vi.fn(async () => ({ id: "addr_new" })),
    placeOrder: wrappedPlaceOrder,
    getOrderStatus: options.getOrderStatusFn ?? vi.fn(async () => makeOrderResponse()),
    initiatePaymentAttempt: vi.fn(async () => ({
      attemptId: "44444444-4444-4444-8444-444444444444",
      orderId: "11111111-1111-4111-8111-111111111111",
      providerOrderId: "order_rzp_123",
      publicKeyId: "rzp_test_123",
      expectedAmountPaise: 210900,
      currency: "INR",
      state: "PENDING" as const,
    })),
    verifyPayment: vi.fn(async () => ({
      attemptId: "44444444-4444-4444-8444-444444444444",
      orderId: "11111111-1111-4111-8111-111111111111",
      state: "CAPTURED" as const,
      signatureVerified: true,
      paymentCaptured: true,
      orderConfirmedByVerification: true,
    })),
  };

  render(
    <ShopperSessionProvider initialSession={{ status: "ANONYMOUS" }}>
      <CartProvider
        initialCart={{
          status: "READY",
          cart: adaptCartResponse(initialDto),
          needsCookieClear: false,
        }}
        clientFactory={() => cartClient}
      >
        <CheckoutPageView
          brandName="Kitroom Apparel"
          initialAccountState={{
            authenticated: false,
            profile: null,
            addresses: [],
            selectedAddressId: null,
          }}
          checkoutClientFactory={() => checkoutClient}
        />
      </CartProvider>
    </ShopperSessionProvider>,
  );

  return { checkoutClient, cartClient, wrappedPlaceOrder };
}

function fillGuestFields() {
  fireEvent.change(screen.getByLabelText(/full name/i), { target: { value: "Aarav Sharma" } });
  fireEvent.change(screen.getByLabelText(/email address/i), {
    target: { value: "aarav@example.com" },
  });
  fireEvent.change(screen.getByLabelText(/indian mobile number/i), {
    target: { value: "9876543210" },
  });
  fireEvent.change(screen.getByLabelText(/address line 1/i), {
    target: { value: "42 Indiranagar 100ft Rd" },
  });
  fireEvent.change(screen.getByLabelText(/^city/i), { target: { value: "Bengaluru" } });
  fireEvent.change(screen.getByLabelText(/state \/ ut/i), { target: { value: "KA" } });
  fireEvent.change(screen.getByLabelText(/6-digit pin code/i), { target: { value: "560001" } });
}

describe("Phase 8E.4 order placement state machine, idempotency, QUOTE_CHANGED, COD, and prepaid handoff", () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it("reuses exact Idempotency-Key across retry and blocks silent key rotation when ambiguous", () => {
    const handoff = {
      quoteId: "99999999-9999-4999-8999-999999999999",
      cartId: "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
      cartVersion: 3,
      createdAt: "2026-12-21T10:00:00Z",
      expiresAt: "2026-12-21T10:10:00Z",
      paymentMethod: "COD" as const,
      placeOrderRequest: {
        quoteId: "99999999-9999-4999-8999-999999999999",
        contactEmail: "aarav@example.com",
        contactPhone: "9876543210",
        paymentMethod: "COD" as const,
      },
      expectedGrandTotal: { amountMinor: 210900, currency: "INR" as const },
      deliverySummary: {
        recipientName: "Aarav Sharma",
        phone: "9876543210",
        line1: "42 Indiranagar",
        city: "Bengaluru",
        stateCode: "KA",
        postalCode: "560001",
      },
    };

    const sig = computeOrderAttemptSignature(handoff);
    expect(sig).toContain("aarav@example.com|9876543210");

    const first = acquireOrderPlacementAttempt(null, handoff, 1000);
    expect(first.mode).toBe("NEW");
    const key1 = first.attempt.idempotencyKey;

    const retrySameAttempt = acquireOrderPlacementAttempt(first.attempt, handoff, 2000);
    expect(retrySameAttempt.mode).toBe("REUSE");
    expect(retrySameAttempt.attempt.idempotencyKey).toBe(key1);

    // Ambiguous timeout -> even if quoteId or contact changes, acquire refuses to mint a duplicate key!
    const ambiguous = { ...first.attempt, status: "AMBIGUOUS" as const };
    const alteredHandoff = {
      ...handoff,
      quoteId: "77777777-7777-4777-8777-777777777777",
      placeOrderRequest: {
        ...handoff.placeOrderRequest,
        quoteId: "77777777-7777-4777-8777-777777777777",
      },
    };
    const resumed = acquireOrderPlacementAttempt(ambiguous, alteredHandoff, 3000);
    expect(resumed.mode).toBe("RESUME_AMBIGUOUS");
    expect(resumed.attempt.idempotencyKey).toBe(key1);

    // Definitive pre-order rejection allocates a fresh key after updated quote/retry
    const rejected = { ...first.attempt, status: "REJECTED" as const };
    const fresh = acquireOrderPlacementAttempt(rejected, alteredHandoff, 4000);
    expect(fresh.mode).toBe("NEW");
    expect(fresh.attempt.idempotencyKey).not.toBe(key1);

    const readyState: CheckoutReadinessState = {
      status: "READY_FOR_ORDER_SUBMISSION",
      blockingReason: null,
      isQuoteExpired: false,
      handoff,
    };
    expect(
      resolveOrderSubmissionState({
        readiness: readyState,
        isSubmitting: false,
        pendingAmbiguousAttempt: ambiguous,
        quoteChangeAckRequired: false,
        lastOrderFailure: null,
        createdOrder: null,
      }),
    ).toBe("OUTCOME_UNKNOWN");

    const timeoutClass = classifyOrderPlacementError(
      new StorefrontApiError({
        status: 504,
        code: "REQUEST_TIMEOUT",
        title: "Timeout",
        detail: "Timed out",
        category: "TIMEOUT",
        violations: [],
        retryable: true,
      }),
    );
    expect(timeoutClass.outcomeCategory).toBe("OUTCOME_UNKNOWN");

    const quoteChangedClass = classifyOrderPlacementError(
      new StorefrontApiError({
        status: 409,
        code: "QUOTE_CHANGED",
        title: "Conflict",
        detail: "Price updated",
        category: "CONFLICT",
        violations: [{ pointer: "/grandTotalPaise", message: "Price increased." }],
        retryable: false,
      }),
    );
    expect(quoteChangedClass.outcomeCategory).toBe("REJECTED_BEFORE_ORDER");
    expect(quoteChangedClass.targetState).toBe("QUOTE_CHANGED");
  });

  it("places guest COD order, shows COD confirmation card despite empty post-conversion cart, and prevents double-click", async () => {
    let resolvePlaceOrder: ((value: OrderPlacementResponse) => void) | null = null;
    const placeOrderMock = vi.fn(
      () =>
        new Promise<OrderPlacementResponse>((resolve) => {
          resolvePlaceOrder = resolve;
        }),
    );

    const { wrappedPlaceOrder } = renderGuestCheckout({
      quoteFn: vi.fn(async () => makeQuote()),
      placeOrderFn: placeOrderMock,
    });

    fillGuestFields();
    await waitFor(() => {
      expect(screen.getByText(/pin 560001 serviceable/i)).toBeTruthy();
    });

    fireEvent.click(screen.getByLabelText(/cash on delivery/i));
    fireEvent.click(screen.getByRole("button", { name: /calculate checkout quote/i }));

    await waitFor(() => {
      expect(screen.getByRole("button", { name: /place cod order/i })).toBeEnabled();
    });

    const codBtn = screen.getByRole("button", { name: /place cod order/i });
    fireEvent.click(codBtn);
    fireEvent.click(codBtn);
    fireEvent.submit(codBtn.closest("form")!);

    await waitFor(() => {
      expect(wrappedPlaceOrder).toHaveBeenCalledTimes(1);
    });

    resolvePlaceOrder!(makeOrderResponse());

    await waitFor(() => {
      expect(screen.getByText(/cash on delivery order confirmed/i)).toBeTruthy();
    });
    expect(screen.getByText("ORD-2026-00001")).toBeTruthy();
    expect(screen.getByText(/collection status: DUE/i)).toBeTruthy();
  });

  it("preserves form inputs on 409 stock conflict and 422 validation error without creating an order", async () => {
    const placeOrderMock = vi
      .fn()
      .mockRejectedValueOnce(
        new StorefrontApiError({
          status: 422,
          code: "VALIDATION_FAILED",
          title: "Validation failed",
          detail: "Contact phone could not be verified.",
          category: "VALIDATION",
          violations: [{ pointer: "/contactPhone", message: "Verify mobile number." }],
          retryable: false,
        }),
      )
      .mockRejectedValueOnce(
        new StorefrontApiError({
          status: 409,
          code: "INSUFFICIENT_STOCK",
          title: "Insufficient stock",
          detail: "Only 0 units remaining for SKU KR-ATKT-M.",
          category: "CONFLICT",
          violations: [],
          retryable: false,
        }),
      );

    renderGuestCheckout({
      quoteFn: vi.fn(async () => makeQuote()),
      placeOrderFn: placeOrderMock,
    });
    fillGuestFields();
    await waitFor(() => {
      expect(screen.getByText(/pin 560001 serviceable/i)).toBeTruthy();
    });

    fireEvent.click(screen.getByLabelText(/cash on delivery/i));
    fireEvent.click(screen.getByRole("button", { name: /calculate checkout quote/i }));
    await waitFor(() => {
      expect(screen.getByRole("button", { name: /place cod order/i })).toBeEnabled();
    });

    // First attempt hits 422
    fireEvent.click(screen.getByRole("button", { name: /place cod order/i }));
    await waitFor(() => {
      expect(screen.getByText(/contact phone could not be verified/i)).toBeTruthy();
    });
    expect((screen.getByLabelText(/full name/i) as HTMLInputElement).value).toBe("Aarav Sharma");
    expect((screen.getByLabelText(/address line 1/i) as HTMLInputElement).value).toBe(
      "42 Indiranagar 100ft Rd",
    );

    // Second attempt (with fresh key after pre-order rejection) hits 409 stock conflict
    fireEvent.click(screen.getByRole("button", { name: /place cod order/i }));
    await waitFor(() => {
      expect(screen.getByText(/only 0 units remaining/i)).toBeTruthy();
    });
    expect(placeOrderMock.mock.calls[0]?.[2]).not.toBe(placeOrderMock.mock.calls[1]?.[2]);
    expect((screen.getByLabelText(/full name/i) as HTMLInputElement).value).toBe("Aarav Sharma");
    expect(screen.getByRole("button", { name: /recalculate quote/i })).toBeTruthy();
  });

  it("handles 409 QUOTE_CHANGED with form preservation, old-vs-new table, explicit acknowledgement, and zero auto-submit", async () => {
    const initialQuote = makeQuote({
      paymentMethod: "PREPAID",
      codFee: { amountMinor: 0, currency: "INR" },
      codPayable: { amountMinor: 0, currency: "INR" },
      grandTotalPayable: { amountMinor: 205900, currency: "INR" },
    });
    const updatedQuote = makeQuote({
      quoteId: "88888888-8888-4888-8888-888888888888",
      paymentMethod: "PREPAID",
      merchandiseSubtotal: { amountMinor: 219900, currency: "INR" },
      merchandisePayable: { amountMinor: 219900, currency: "INR" },
      shippingPayable: { amountMinor: 8000, currency: "INR" },
      codFee: { amountMinor: 0, currency: "INR" },
      codPayable: { amountMinor: 0, currency: "INR" },
      totalGst: { amountMinor: 24364, currency: "INR" },
      grandTotalPayable: { amountMinor: 227900, currency: "INR" },
    });

    const quoteMock = vi
      .fn()
      .mockResolvedValueOnce(initialQuote)
      .mockResolvedValueOnce(updatedQuote);

    const placeOrderMock = vi
      .fn()
      .mockRejectedValueOnce(
        new StorefrontApiError({
          status: 409,
          code: "QUOTE_CHANGED",
          title: "Checkout quote changed",
          detail: "Shipping and product price updated.",
          category: "CONFLICT",
          violations: [{ pointer: "/grandTotalPaise", message: "Grand total increased." }],
          retryable: false,
        }),
      )
      .mockResolvedValueOnce(
        makeOrderResponse({
          orderId: "22222222-2222-4222-8222-222222222222",
          orderNumber: "ORD-2026-00002",
          status: "PENDING_PAYMENT",
          paymentMethod: "PREPAID",
          codCollectionStatus: undefined,
          grandTotalPaise: 227900,
        }),
      );

    renderGuestCheckout({ quoteFn: quoteMock, placeOrderFn: placeOrderMock });
    fillGuestFields();
    await waitFor(() => {
      expect(screen.getByText(/pin 560001 serviceable/i)).toBeTruthy();
    });

    fireEvent.click(screen.getByRole("button", { name: /calculate checkout quote/i }));
    await waitFor(() => {
      expect(screen.getByRole("button", { name: /continue to payment/i })).toBeEnabled();
    });

    fireEvent.click(screen.getByRole("button", { name: /continue to payment/i }));

    await waitFor(() => {
      expect(screen.getByText(/quote changed — review and accept updated totals/i)).toBeTruthy();
    });
    // Preserves form values
    expect((screen.getByLabelText(/full name/i) as HTMLInputElement).value).toBe("Aarav Sharma");
    expect((screen.getByLabelText(/address line 1/i) as HTMLInputElement).value).toBe(
      "42 Indiranagar 100ft Rd",
    );
    // Must not auto-submit updated quote!
    expect(placeOrderMock).toHaveBeenCalledTimes(1);
    expect(screen.getByRole("button", { name: /continue to payment/i })).toBeDisabled();

    // Explicit acceptance unlocks submission
    fireEvent.click(screen.getByRole("button", { name: /accept updated quote/i }));
    expect(screen.getByRole("button", { name: /continue to payment/i })).toBeEnabled();

    fireEvent.click(screen.getByRole("button", { name: /continue to payment/i }));
    await waitFor(() => {
      expect(screen.getByText(/prepaid order created — payment pending/i)).toBeTruthy();
    });
    expect(screen.getByText("ORD-2026-00002")).toBeTruthy();

    const handoff = createPhase8E5PaymentHandoff(
      makeOrderResponse({
        orderId: "22222222-2222-4222-8222-222222222222",
        orderNumber: "ORD-2026-00002",
        status: "PENDING_PAYMENT",
        paymentMethod: "PREPAID",
        grandTotalPaise: 227900,
      }),
    );
    expect(handoff?.paymentMethod).toBe("PREPAID");
    expect(handoff?.status).toBe("PENDING_PAYMENT");
  });

  it("recovers ambiguous timeout safely by reusing the exact same Idempotency-Key", async () => {
    const quote = makeQuote({
      paymentMethod: "PREPAID",
      codFee: { amountMinor: 0, currency: "INR" },
      codPayable: { amountMinor: 0, currency: "INR" },
    });
    const placeOrderMock = vi
      .fn()
      .mockRejectedValueOnce(
        new StorefrontApiError({
          status: 504,
          code: "REQUEST_TIMEOUT",
          title: "Timeout",
          detail: "Timed out waiting for response",
          category: "TIMEOUT",
          violations: [],
          retryable: true,
        }),
      )
      .mockResolvedValueOnce(
        makeOrderResponse({
          orderId: "33333333-3333-4333-8333-333333333333",
          orderNumber: "ORD-2026-00003",
          status: "PENDING_PAYMENT",
          paymentMethod: "PREPAID",
          codCollectionStatus: undefined,
          idempotentReplay: true,
        }),
      );

    renderGuestCheckout({ quoteFn: vi.fn(async () => quote), placeOrderFn: placeOrderMock });
    fillGuestFields();
    await waitFor(() => {
      expect(screen.getByText(/pin 560001 serviceable/i)).toBeTruthy();
    });

    fireEvent.click(screen.getByRole("button", { name: /calculate checkout quote/i }));
    await waitFor(() => {
      expect(screen.getByRole("button", { name: /continue to payment/i })).toBeEnabled();
    });

    fireEvent.click(screen.getByRole("button", { name: /continue to payment/i }));

    await waitFor(() => {
      expect(screen.getByText(/order confirmation outcome unverified/i)).toBeTruthy();
    });
    expect(screen.getByRole("button", { name: /continue to payment/i })).toBeDisabled();

    // Even if contact field is edited while ambiguous, safe retry reuses EXACT same idempotency key + payload!
    fireEvent.change(screen.getByLabelText(/full name/i), { target: { value: "Edited Name" } });
    fireEvent.click(screen.getByRole("button", { name: /verify order status \(safe retry\)/i }));

    await waitFor(() => {
      expect(screen.getByText(/prepaid order created — payment pending/i)).toBeTruthy();
    });
    expect(placeOrderMock).toHaveBeenCalledTimes(2);
    expect(placeOrderMock.mock.calls[0]?.[2]).toBe(placeOrderMock.mock.calls[1]?.[2]);
    expect(screen.getByText(/idempotent replay/i)).toBeTruthy();
  });
});
