// @vitest-environment node

import { describe, expect, it, vi } from "vitest";
import type { CheckoutQuoteResponse } from "@commerceos/api-client";
import type { CartSnapshot } from "../lib/cart/cart-contract";
import { detectQuoteFinancialDelta } from "../lib/checkout/checkout-contract";
import { classifyCheckoutError } from "../lib/checkout/checkout-errors";
import {
  computeQuoteInputFingerprint,
  evaluateCheckoutReadiness,
} from "../lib/checkout/checkout-readiness";
import { resolveSsrCheckoutAccountState } from "../lib/checkout/checkout-server";
import {
  mapViolationsToFieldErrors,
  normalizeCheckoutPhone,
  normalizeCouponCodeInput,
  validateCheckoutAddress,
  validateCheckoutContact,
  validatePinFormat,
} from "../lib/checkout/checkout-validation";
import type { ServerStorefrontEnv } from "../lib/config/env.server";
import { StorefrontApiError } from "../lib/api/errors";

const TEST_SECRET = Buffer.alloc(32, 0x4c).toString("base64");

function makeEnv(): ServerStorefrontEnv {
  return {
    nodeEnv: "test",
    backendOrigin: "http://127.0.0.1:8080",
    internalHmacSecret: TEST_SECRET,
    baseDomain: "commerceos.local",
    trustForwardedHost: false,
    trustedProxyHosts: [],
    requestTimeoutMs: 2000,
  };
}

function makeReadyCart(overrides: Partial<CartSnapshot> = {}): CartSnapshot {
  return {
    cartId: "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
    guestCart: true,
    status: "ACTIVE",
    version: 3,
    expiresAt: "2026-12-22T12:00:00Z",
    appliedCouponCode: null,
    coupon: null,
    items: [
      {
        itemId: "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
        productId: "cccccccc-cccc-4ccc-8ccc-cccccccccccc",
        productTitle: "Aero Training Knit Top",
        productSlug: "aero-training-knit-top",
        variantId: "dddddddd-dddd-4ddd-8ddd-dddddddddddd",
        sku: "KR-ATKT-M",
        optionSignature: "SIZE:M",
        quantity: 2,
        configurationHash: "sha256:abc",
        selections: [],
        baseUnitPrice: { amountMinor: 199900, currency: "INR" },
        addonUnitDelta: { amountMinor: 0, currency: "INR" },
        configuredUnitPrice: { amountMinor: 199900, currency: "INR" },
        lineSubtotal: { amountMinor: 399800, currency: "INR" },
        lineDiscount: { amountMinor: 0, currency: "INR" },
        estimatedLineTax: { amountMinor: 0, currency: "INR" },
        estimatedLineTotal: { amountMinor: 399800, currency: "INR" },
        available: true,
        availableQuantity: 8,
        version: 1,
      },
    ],
    totalUnits: 2,
    merchandiseSubtotal: { amountMinor: 399800, currency: "INR" },
    discountTotal: { amountMinor: 0, currency: "INR" },
    estimatedTaxTotal: { amountMinor: 0, currency: "INR" },
    estimatedGrandTotal: { amountMinor: 399800, currency: "INR" },
    gstRegistrationType: "REGULAR",
    pricingMode: "STOREFRONT_PREVIEW",
    pricingAuthoritativeEstimate: false,
    warnings: [],
    ...overrides,
  };
}

function makeQuote(overrides: Partial<CheckoutQuoteResponse> = {}): CheckoutQuoteResponse {
  return {
    quoteId: "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee",
    cartId: "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
    cartVersion: 3,
    guestCart: true,
    paymentMethod: "PREPAID",
    currency: "INR",
    appliedCouponCode: undefined,
    items: [],
    deliveryAddress: {
      recipientName: "Aarav Sharma",
      phone: "9876543210",
      line1: "Flat 402 Indiranagar",
      city: "Bengaluru",
      stateCode: "KA",
      postalCode: "560001",
      country: "IN",
    },
    merchandiseSubtotal: { amountMinor: 399800, currency: "INR" },
    merchandiseDiscount: { amountMinor: 0, currency: "INR" },
    merchandisePayable: { amountMinor: 399800, currency: "INR" },
    shippingBeforeDiscount: { amountMinor: 6000, currency: "INR" },
    shippingDiscount: { amountMinor: 0, currency: "INR" },
    shippingPayable: { amountMinor: 6000, currency: "INR" },
    codFee: { amountMinor: 0, currency: "INR" },
    codPayable: { amountMinor: 0, currency: "INR" },
    totalTaxableAmount: { amountMinor: 360536, currency: "INR" },
    gstBreakdown: {
      cgst: { amountMinor: 22632, currency: "INR" },
      sgst: { amountMinor: 22632, currency: "INR" },
      utgst: { amountMinor: 0, currency: "INR" },
      igst: { amountMinor: 0, currency: "INR" },
      totalGst: { amountMinor: 45264, currency: "INR" },
      gstRegistrationType: "REGULAR",
      taxInclusivePricing: true,
      supplyType: "INTRA_STATE",
    },
    totalGst: { amountMinor: 45264, currency: "INR" },
    grandTotalPayable: { amountMinor: 405800, currency: "INR" },
    createdAt: "2026-12-21T10:00:00Z",
    expiresAt: "2026-12-21T10:10:00Z",
    ...overrides,
  };
}

describe("Phase 8E.3 checkout validation, readiness, error classification, and SSR account continuity", () => {
  it("normalizes Indian mobile numbers, addresses, PINs, and coupon codes per backend policy", () => {
    expect(normalizeCheckoutPhone("+91 98765-43210").value).toBe("9876543210");
    expect(normalizeCheckoutPhone("09876543210").value).toBe("9876543210");
    expect(normalizeCheckoutPhone("1234567890").error).toBeTruthy();

    const contact = validateCheckoutContact({
      recipientName: "  Aarav Sharma ",
      email: "Aarav@Example.COM ",
      phone: "+91 9876543210",
    });
    expect(contact.valid).toBe(true);
    expect(contact.normalized).toEqual({
      recipientName: "Aarav Sharma",
      email: "aarav@example.com",
      phone: "9876543210",
    });

    const address = validateCheckoutAddress(
      { recipientName: "Aarav Sharma", email: "aarav@example.com", phone: "9876543210" },
      {
        line1: "402 Indiranagar 100ft Rd",
        line2: "",
        city: "Bengaluru",
        stateCode: "ka",
        postalCode: "560001",
        country: "IN",
      },
    );
    expect(address.valid).toBe(true);
    expect(address.guestAddress).toEqual({
      recipientName: "Aarav Sharma",
      phone: "9876543210",
      line1: "402 Indiranagar 100ft Rd",
      city: "Bengaluru",
      stateCode: "KA",
      postalCode: "560001",
      country: "IN",
    });

    const badPin = validateCheckoutAddress(
      { recipientName: "Aarav Sharma", email: "aarav@example.com", phone: "9876543210" },
      {
        line1: "402 Road",
        line2: "",
        city: "Bengaluru",
        stateCode: "INVALID",
        postalCode: "012345",
        country: "IN",
      },
    );
    expect(badPin.valid).toBe(false);
    expect(badPin.errors.postalCode).toBeTruthy();
    expect(badPin.errors.stateCode).toBeTruthy();

    expect(normalizeCouponCodeInput("  kit10 ").normalizedCode).toBe("KIT10");
    expect(normalizeCouponCodeInput("ab").valid).toBe(false);
    expect(validatePinFormat("560001").valid).toBe(true);
    expect(validatePinFormat("056001").valid).toBe(false);
  });

  it("maps backend JSON Pointer field violations without dropping field semantics", () => {
    const mapped = mapViolationsToFieldErrors([
      { pointer: "/guestAddress/postalCode", message: "Invalid destination PIN." },
      { pointer: "/contactEmail", message: "Email format invalid." },
      { pointer: "/couponCode", message: "Invalid code." },
    ]);
    expect(mapped).toEqual({
      postalCode: "Invalid destination PIN.",
      email: "Email format invalid.",
      couponCode: "Invalid code.",
    });

    const quoteChangedErr = classifyCheckoutError(
      new StorefrontApiError({
        status: 409,
        code: "QUOTE_CHANGED",
        title: "Conflict",
        detail: "Shipping charge changed.",
        category: "CONFLICT",
        violations: [{ pointer: "/grandTotalPaise", message: "Total updated" }],
        retryable: false,
      }),
    );
    expect(quoteChangedErr.kind).toBe("QUOTE_CHANGED");
  });

  it("tracks readiness transitions, invalidation, expiry, financial deltas, and non-secret 8E.4 handoff", () => {
    const contact = {
      recipientName: "Aarav Sharma",
      email: "aarav@example.com",
      phone: "9876543210",
    };
    const address = {
      line1: "Flat 402 Indiranagar",
      line2: "",
      city: "Bengaluru",
      stateCode: "KA",
      postalCode: "560001",
      country: "IN" as const,
    };
    const cart = makeReadyCart();
    const quote = makeQuote();
    const fingerprint = computeQuoteInputFingerprint({
      cartId: cart.cartId,
      cartVersion: cart.version,
      appliedCouponCode: null,
      isAuthenticated: false,
      selectedAddressId: null,
      contact,
      address,
      paymentMethod: "PREPAID",
    });

    const ready = evaluateCheckoutReadiness({
      cart,
      isCartMutating: false,
      isAuthenticated: false,
      selectedAddressId: null,
      contact,
      address,
      serviceability: {
        status: "SERVICEABLE",
        postalCode: "560001",
        serviceable: true,
        codAvailable: true,
        message: null,
      },
      paymentMethod: "PREPAID",
      quote,
      quoteFingerprint: fingerprint,
      currentFingerprint: fingerprint,
      isQuotePending: false,
      nowMs: Date.parse("2026-12-21T10:05:00Z"),
    });

    expect(ready.status).toBe("READY_FOR_ORDER_SUBMISSION");
    expect(ready.handoff?.placeOrderRequest).toEqual({
      quoteId: "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee",
      contactEmail: "aarav@example.com",
      contactPhone: "9876543210",
      paymentMethod: "PREPAID",
    });
    expect(Object.keys(ready.handoff!.placeOrderRequest)).not.toContain("grandTotalPaise");
    expect(Object.keys(ready.handoff!.placeOrderRequest)).not.toContain("tenantId");

    // Quote expired when now >= expiresAt
    const expired = evaluateCheckoutReadiness({
      cart,
      isCartMutating: false,
      isAuthenticated: false,
      selectedAddressId: null,
      contact,
      address,
      serviceability: {
        status: "SERVICEABLE",
        postalCode: "560001",
        serviceable: true,
        codAvailable: true,
        message: null,
      },
      paymentMethod: "PREPAID",
      quote,
      quoteFingerprint: fingerprint,
      currentFingerprint: fingerprint,
      isQuotePending: false,
      nowMs: Date.parse("2026-12-21T10:11:00Z"),
    });
    expect(expired.status).toBe("QUOTE_EXPIRED");
    expect(expired.handoff).toBeNull();

    // Changed coupon/cart invalidates quote
    const changedFp = computeQuoteInputFingerprint({
      cartId: cart.cartId,
      cartVersion: 4,
      appliedCouponCode: "KIT10",
      isAuthenticated: false,
      selectedAddressId: null,
      contact,
      address,
      paymentMethod: "PREPAID",
    });
    const invalidated = evaluateCheckoutReadiness({
      cart: makeReadyCart({ version: 4, appliedCouponCode: "KIT10" }),
      isCartMutating: false,
      isAuthenticated: false,
      selectedAddressId: null,
      contact,
      address,
      serviceability: {
        status: "SERVICEABLE",
        postalCode: "560001",
        serviceable: true,
        codAvailable: true,
        message: null,
      },
      paymentMethod: "PREPAID",
      quote,
      quoteFingerprint: fingerprint,
      currentFingerprint: changedFp,
      isQuotePending: false,
      nowMs: Date.parse("2026-12-21T10:05:00Z"),
    });
    expect(invalidated.status).toBe("QUOTE_INVALIDATED");
    expect(invalidated.handoff).toBeNull();

    // Detect quote delta
    const updatedQuote = makeQuote({
      quoteId: "ffffffff-ffff-4fff-8fff-ffffffffffff",
      paymentMethod: "COD",
      codFee: { amountMinor: 5000, currency: "INR" },
      codPayable: { amountMinor: 5000, currency: "INR" },
      grandTotalPayable: { amountMinor: 410800, currency: "INR" },
    });
    const delta = detectQuoteFinancialDelta(quote, updatedQuote);
    expect(delta).not.toBeNull();
    expect(delta?.previousGrandTotalMinor).toBe(405800);
    expect(delta?.nextGrandTotalMinor).toBe(410800);
    expect(delta?.changedFields).toContain("Cash on Delivery fee updated");
  });

  it("skips account calls for guest checkout and resolves profile + saved addresses for signed-in shoppers", async () => {
    const guestSpy = vi.fn();
    const guestAccount = await resolveSsrCheckoutAccountState({
      session: { status: "ANONYMOUS" },
      headers: new Headers({ host: "kitroom.commerceos.local" }),
      resolvedHost: "kitroom.commerceos.local",
      resolvedPort: null,
      env: makeEnv(),
      fetchImpl: guestSpy as unknown as typeof fetch,
    });
    expect(guestSpy).not.toHaveBeenCalled();
    expect(guestAccount.authenticated).toBe(false);

    const shopperSpy = vi.fn(async (input: RequestInfo | URL) => {
      const url = typeof input === "string" ? input : input.toString();
      if (url.endsWith("/api/v1/account/profile")) {
        return new Response(
          JSON.stringify({
            id: "11111111-1111-4111-8111-111111111111",
            normalizedEmail: "asha@kitroom.example",
            displayName: "Asha QA",
            phone: "9876501234",
            emailVerified: true,
          }),
          { status: 200, headers: { "content-type": "application/json" } },
        );
      }
      return new Response(
        JSON.stringify({
          items: [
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
        }),
        { status: 200, headers: { "content-type": "application/json" } },
      );
    });

    const authAccount = await resolveSsrCheckoutAccountState({
      session: {
        status: "AUTHENTICATED",
        shopper: {
          displayName: "Asha QA",
          emailMasked: "a***@kitroom.example",
          emailVerified: true,
        },
      },
      headers: new Headers({
        host: "kitroom.commerceos.local",
        cookie: "cos_shopper=tok_123",
      }),
      resolvedHost: "kitroom.commerceos.local",
      resolvedPort: null,
      env: makeEnv(),
      fetchImpl: shopperSpy as unknown as typeof fetch,
    });
    expect(authAccount.authenticated).toBe(true);
    expect(authAccount.profile?.normalizedEmail).toBe("asha@kitroom.example");
    expect(authAccount.addresses).toHaveLength(1);
    expect(authAccount.selectedAddressId).toBe("22222222-2222-4222-8222-222222222222");
  });
});
