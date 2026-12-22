import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import type { CartResponse, CheckoutQuoteResponse } from "@commerceos/api-client";
import { ShopperSessionProvider } from "../components/auth/ShopperSessionProvider";
import { CartProvider } from "../components/cart/CartProvider";
import { CheckoutPageView } from "../components/checkout/CheckoutPageView";
import type { BrowserCartClient } from "../lib/cart/cart-client";
import { adaptCartResponse } from "../lib/cart/cart-contract";
import type { BrowserCheckoutClient } from "../lib/checkout/checkout-client";
import { StorefrontApiError } from "../lib/api/errors";

function makeCartResponse(overrides: Partial<CartResponse> = {}): CartResponse {
  return {
    cartId: "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
    guestCart: true,
    status: "ACTIVE",
    version: 2,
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

function makeQuoteResponse(overrides: Partial<CheckoutQuoteResponse> = {}): CheckoutQuoteResponse {
  return {
    quoteId: "99999999-9999-4999-8999-999999999999",
    cartId: "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
    cartVersion: 2,
    guestCart: true,
    paymentMethod: "PREPAID",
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
    codFee: { amountMinor: 0, currency: "INR" },
    codPayable: { amountMinor: 0, currency: "INR" },
    totalTaxableAmount: { amountMinor: 183839, currency: "INR" },
    gstBreakdown: {
      cgst: { amountMinor: 11030, currency: "INR" },
      sgst: { amountMinor: 11031, currency: "INR" },
      utgst: { amountMinor: 0, currency: "INR" },
      igst: { amountMinor: 0, currency: "INR" },
      totalGst: { amountMinor: 22061, currency: "INR" },
      gstRegistrationType: "REGULAR",
      taxInclusivePricing: true,
      supplyType: "INTRA_STATE",
    },
    totalGst: { amountMinor: 22061, currency: "INR" },
    grandTotalPayable: { amountMinor: 205900, currency: "INR" },
    createdAt: new Date(Date.now() - 10_000).toISOString(),
    expiresAt: new Date(Date.now() + 9 * 60_000).toISOString(),
    ...overrides,
  };
}

function makeMockClients(options: {
  cart?: CartResponse;
  quoteFn?: BrowserCheckoutClient["createQuote"];
  serviceabilityFn?: BrowserCheckoutClient["checkServiceability"];
  applyCouponFn?: BrowserCartClient["applyCoupon"];
  removeCouponFn?: BrowserCartClient["removeCoupon"];
  placeOrderFn?: BrowserCheckoutClient["placeOrder"];
  getOrderStatusFn?: BrowserCheckoutClient["getOrderStatus"];
}) {
  const initialDto = options.cart ?? makeCartResponse();
  const cartClient: BrowserCartClient = {
    basePath: "/api",
    getCart: vi.fn(async () => initialDto),
    getCsrfToken: vi.fn(async () => ({ csrfToken: "csrf_123" })),
    addItem: vi.fn(async () => initialDto),
    updateItemQuantity: vi.fn(async () => initialDto),
    removeItem: vi.fn(async () => initialDto),
    applyCoupon:
      options.applyCouponFn ??
      vi.fn(async ({ couponCode }) =>
        makeCartResponse({
          version: 3,
          appliedCouponCode: couponCode,
          coupon: {
            appliedCode: couponCode,
            eligible: true,
            discountType: "FIXED",
            eligibleBasis: { amountMinor: 199900, currency: "INR" },
            discountAmount: { amountMinor: 20000, currency: "INR" },
          },
          discountTotal: { amountMinor: 20000, currency: "INR" },
          estimatedGrandTotal: { amountMinor: 179900, currency: "INR" },
        }),
      ),
    removeCoupon:
      options.removeCouponFn ??
      vi.fn(async () => makeCartResponse({ version: 4, appliedCouponCode: undefined })),
    clearCart: vi.fn(async () => initialDto),
    mergeGuestCart: vi.fn(async () => initialDto),
  };

  const checkoutClient: BrowserCheckoutClient = {
    basePath: "/api",
    getCsrfToken: vi.fn(async () => ({ csrfToken: "csrf_123" })),
    checkServiceability:
      options.serviceabilityFn ??
      vi.fn(async (postalCode: string) => ({
        postalCode,
        serviceable: postalCode !== "700001",
        codAvailable: postalCode === "560001",
      })),
    createQuote: options.quoteFn ?? vi.fn(async () => makeQuoteResponse()),
    getAccountProfile: vi.fn(async () => ({})),
    listAccountAddresses: vi.fn(async () => ({ items: [] })),
    createAccountAddress: vi.fn(async () => ({ id: "addr_new" })),
    placeOrder:
      options.placeOrderFn ??
      vi.fn(async () => ({
        orderId: "11111111-1111-4111-8111-111111111111",
        orderNumber: "ORD-2026-00001",
        status: "PENDING_PAYMENT" as const,
        paymentMethod: "PREPAID" as const,
        currency: "INR",
        grandTotalPaise: 205900,
      })),
    getOrderStatus:
      options.getOrderStatusFn ??
      vi.fn(async () => ({
        orderId: "11111111-1111-4111-8111-111111111111",
        orderNumber: "ORD-2026-00001",
        status: "PENDING_PAYMENT" as const,
        paymentMethod: "PREPAID" as const,
        currency: "INR",
        grandTotalPaise: 205900,
      })),
    initiatePaymentAttempt: vi.fn(async () => ({
      attemptId: "44444444-4444-4444-8444-444444444444",
      orderId: "11111111-1111-4111-8111-111111111111",
      providerOrderId: "order_rzp_123",
      publicKeyId: "rzp_test_123",
      expectedAmountPaise: 205900,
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

  return { initialDto, cartClient, checkoutClient };
}

function fillGuestForm(pin = "560001") {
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
  fireEvent.change(screen.getByLabelText(/6-digit pin code/i), { target: { value: pin } });
}

describe("CheckoutPageView (8E.3)", () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it("handles empty cart recovery without creating orders or quotes", () => {
    const emptyCart = adaptCartResponse(
      makeCartResponse({ status: "EMPTY", items: [], totalUnits: 0 }),
    );
    const { cartClient, checkoutClient } = makeMockClients({});

    render(
      <ShopperSessionProvider initialSession={{ status: "ANONYMOUS" }}>
        <CartProvider
          initialCart={{ status: "EMPTY", cart: emptyCart, needsCookieClear: false }}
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

    expect(screen.getByText(/your shopping bag is empty/i)).toBeTruthy();
    expect(checkoutClient.createQuote).not.toHaveBeenCalled();
  });

  it("completes guest-first checkout serviceability, coupon apply/reject preserving inputs, quote calculation, and invalidation", async () => {
    const applyCouponMock = vi
      .fn()
      .mockRejectedValueOnce(
        new StorefrontApiError({
          status: 409,
          code: "COUPON_INVALID",
          title: "Invalid coupon",
          detail: "Coupon BADCODE is expired or unknown.",
          category: "CONFLICT",
          violations: [],
          retryable: false,
        }),
      )
      .mockResolvedValueOnce(
        makeCartResponse({
          version: 3,
          appliedCouponCode: "KIT10",
          coupon: {
            appliedCode: "KIT10",
            eligible: true,
            discountType: "FIXED",
            eligibleBasis: { amountMinor: 199900, currency: "INR" },
            discountAmount: { amountMinor: 20000, currency: "INR" },
          },
          discountTotal: { amountMinor: 20000, currency: "INR" },
          estimatedGrandTotal: { amountMinor: 179900, currency: "INR" },
        }),
      );

    const createQuoteMock = vi
      .fn()
      .mockResolvedValueOnce(
        makeQuoteResponse({
          cartVersion: 3,
          appliedCouponCode: "KIT10",
          merchandiseDiscount: { amountMinor: 20000, currency: "INR" },
          merchandisePayable: { amountMinor: 179900, currency: "INR" },
          grandTotalPayable: { amountMinor: 185900, currency: "INR" },
        }),
      )
      .mockResolvedValueOnce(
        makeQuoteResponse({
          quoteId: "88888888-8888-4888-8888-888888888888",
          cartVersion: 3,
          appliedCouponCode: "KIT10",
          paymentMethod: "COD",
          codFee: { amountMinor: 5000, currency: "INR" },
          codPayable: { amountMinor: 5000, currency: "INR" },
          merchandiseDiscount: { amountMinor: 20000, currency: "INR" },
          merchandisePayable: { amountMinor: 179900, currency: "INR" },
          grandTotalPayable: { amountMinor: 190900, currency: "INR" },
        }),
      );

    const { initialDto, cartClient, checkoutClient } = makeMockClients({
      applyCouponFn: applyCouponMock,
      quoteFn: createQuoteMock,
    });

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

    fillGuestForm("560001");

    await waitFor(() => {
      expect(screen.getByText(/pin 560001 serviceable/i)).toBeTruthy();
    });

    // Reject coupon -> inputs remain intact!
    fireEvent.change(screen.getByLabelText(/enter promo code/i), { target: { value: "BADCODE" } });
    fireEvent.click(screen.getByRole("button", { name: /apply coupon/i }));
    await waitFor(() => {
      expect(screen.getByText(/coupon badcode is expired or unknown/i)).toBeTruthy();
    });
    expect((screen.getByLabelText(/full name/i) as HTMLInputElement).value).toBe("Aarav Sharma");
    expect((screen.getByLabelText(/address line 1/i) as HTMLInputElement).value).toBe(
      "42 Indiranagar 100ft Rd",
    );

    // Apply valid coupon
    fireEvent.change(screen.getByLabelText(/enter promo code/i), { target: { value: "kit10" } });
    fireEvent.click(screen.getByRole("button", { name: /apply coupon/i }));
    await waitFor(() => {
      expect(screen.getByText("KIT10")).toBeTruthy();
    });

    // Calculate authoritative quote
    fireEvent.click(screen.getByRole("button", { name: /calculate checkout quote/i }));
    await waitFor(() => {
      expect(screen.getByText(/ready to create prepaid order/i)).toBeTruthy();
    });
    expect(createQuoteMock).toHaveBeenCalledWith(
      expect.objectContaining({
        cartVersion: 3,
        paymentMethod: "PREPAID",
        guestAddress: expect.objectContaining({ postalCode: "560001" }),
      }),
      "csrf_123",
    );
    expect(screen.getByRole("button", { name: /continue to payment/i })).toBeEnabled();

    // Switching payment method to COD invalidates prior quote and displays recalculation CTA
    fireEvent.click(screen.getByLabelText(/cash on delivery/i));
    await waitFor(() => {
      expect(screen.getByText(/checkout inputs changed — quote refresh required/i)).toBeTruthy();
    });

    fireEvent.click(screen.getByRole("button", { name: /calculate updated quote/i }));
    await waitFor(() => {
      expect(screen.getByText(/quote changed — review and accept updated totals/i)).toBeTruthy();
      expect(screen.getByText(/^cash on delivery fee$/i)).toBeTruthy();
    });
    // Explicitly requires acceptance before Place COD order enables
    expect(screen.getByRole("button", { name: /place cod order/i })).toBeDisabled();
    fireEvent.click(screen.getByRole("button", { name: /accept updated quote/i }));
    expect(screen.getByRole("button", { name: /place cod order/i })).toBeEnabled();
  });

  it("disables COD for prepaid-only PIN, blocks non-serviceable PIN, and preserves inputs on 422 quote failure", async () => {
    const createQuoteMock = vi.fn().mockRejectedValueOnce(
      new StorefrontApiError({
        status: 422,
        code: "VALIDATION_FAILED",
        title: "Validation failed",
        detail: "Address line 1 cannot contain invalid symbols.",
        category: "VALIDATION",
        violations: [{ pointer: "/guestAddress/line1", message: "Refine address line 1." }],
        retryable: false,
      }),
    );

    const { initialDto, cartClient, checkoutClient } = makeMockClients({
      quoteFn: createQuoteMock,
    });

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

    // 400001 is serviceable, prepaid-only
    fillGuestForm("400001");
    await waitFor(() => {
      expect(screen.getByText(/prepaid-only delivery destination/i)).toBeTruthy();
    });
    expect(screen.getByLabelText(/cash on delivery/i)).toBeDisabled();

    // Trigger 422 on quote -> input preserved + inline error rendered
    fireEvent.click(screen.getByRole("button", { name: /calculate checkout quote/i }));
    await waitFor(() => {
      expect(screen.getAllByText("Refine address line 1.").length).toBeGreaterThanOrEqual(1);
    });
    expect((screen.getByLabelText(/address line 1/i) as HTMLInputElement).value).toBe(
      "42 Indiranagar 100ft Rd",
    );

    // Non-serviceable PIN 700001
    fireEvent.change(screen.getByLabelText(/6-digit pin code/i), { target: { value: "700001" } });
    await waitFor(() => {
      expect(screen.getByText(/pin 700001 is not serviceable/i)).toBeTruthy();
    });
    expect(screen.getByRole("button", { name: /calculate checkout quote/i })).toBeDisabled();
  });

  it("supports authenticated shopper saved address quote submission with addressId and recovers on expired quote", async () => {
    const expiredQuote = makeQuoteResponse({
      cartVersion: 2,
      expiresAt: new Date(Date.now() - 5_000).toISOString(),
    });
    const freshQuote = makeQuoteResponse({
      quoteId: "77777777-7777-4777-8777-777777777777",
      cartVersion: 2,
      guestCart: false,
      deliveryAddress: {
        addressId: "22222222-2222-4222-8222-222222222222",
        recipientName: "Asha QA",
        phone: "9876501234",
        line1: "22 MG Road",
        city: "Bengaluru",
        stateCode: "KA",
        postalCode: "560001",
        country: "IN",
      },
    });
    const createQuoteMock = vi
      .fn()
      .mockResolvedValueOnce(expiredQuote)
      .mockResolvedValueOnce(freshQuote);

    const { initialDto, cartClient, checkoutClient } = makeMockClients({
      cart: makeCartResponse({ guestCart: false }),
      quoteFn: createQuoteMock,
    });

    render(
      <ShopperSessionProvider
        initialSession={{
          status: "AUTHENTICATED",
          shopper: {
            displayName: "Asha QA",
            emailMasked: "a***@kitroom.example",
            emailVerified: true,
          },
        }}
      >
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
              authenticated: true,
              profile: {
                id: "cust_1",
                normalizedEmail: "asha@kitroom.example",
                displayName: "Asha QA",
                phone: "9876501234",
              },
              addresses: [
                {
                  id: "22222222-2222-4222-8222-222222222222",
                  recipientName: "Asha QA",
                  phone: "9876501234",
                  line1: "22 MG Road",
                  city: "Bengaluru",
                  stateCode: "KA",
                  postalCode: "560001",
                  country: "IN",
                  defaultFlag: true,
                },
              ],
              selectedAddressId: "22222222-2222-4222-8222-222222222222",
            }}
            checkoutClientFactory={() => checkoutClient}
          />
        </CartProvider>
      </ShopperSessionProvider>,
    );

    await waitFor(() => {
      expect(screen.getByText(/pin 560001 serviceable/i)).toBeTruthy();
    });

    // First quote returns expired timestamp -> UI enters QUOTE_EXPIRED with Refresh action
    fireEvent.click(screen.getByRole("button", { name: /calculate checkout quote/i }));
    await waitFor(() => {
      expect(screen.getByText(/authoritative checkout quote expired/i)).toBeTruthy();
    });
    expect(createQuoteMock).toHaveBeenCalledWith(
      {
        cartVersion: 2,
        addressId: "22222222-2222-4222-8222-222222222222",
        paymentMethod: "PREPAID",
      },
      "csrf_123",
    );

    // Refresh quote recovers to READY_FOR_ORDER_SUBMISSION
    fireEvent.click(screen.getByRole("button", { name: /^refresh quote$/i }));
    await waitFor(() => {
      expect(screen.getByText(/ready to create prepaid order/i)).toBeTruthy();
    });
  });
});
