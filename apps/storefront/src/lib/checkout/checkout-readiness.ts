import { canProceedToCheckout, type CartSnapshot } from "../cart/cart-contract";
import {
  readMoneyMinor,
  type CheckoutAddressFormValues,
  type CheckoutContactFormValues,
  type CheckoutPaymentMethod,
  type CheckoutQuoteResponse,
  type CheckoutServiceabilityState,
  type Phase8E4OrderSubmissionHandoff,
} from "./checkout-contract";
import { validateCheckoutAddress, validateCheckoutContact } from "./checkout-validation";

export type CheckoutReadinessStatus =
  | "EMPTY_CART"
  | "INVALID_CART"
  | "INCOMPLETE_CONTACT"
  | "INVALID_ADDRESS"
  | "UNSERVICEABLE_ADDRESS"
  | "PAYMENT_SELECTION_REQUIRED"
  | "QUOTE_PENDING"
  | "QUOTE_EXPIRED"
  | "QUOTE_INVALIDATED"
  | "READY_FOR_ORDER_SUBMISSION";

export interface CheckoutReadinessState {
  readonly status: CheckoutReadinessStatus;
  readonly blockingReason: string | null;
  readonly isQuoteExpired: boolean;
  readonly handoff: Phase8E4OrderSubmissionHandoff | null;
}

export interface ComputeQuoteFingerprintInput {
  readonly cartId: string | null;
  readonly cartVersion: number;
  readonly appliedCouponCode: string | null;
  readonly isAuthenticated: boolean;
  readonly selectedAddressId: string | null;
  readonly contact: CheckoutContactFormValues;
  readonly address: CheckoutAddressFormValues;
  readonly paymentMethod: CheckoutPaymentMethod;
}

export function computeQuoteInputFingerprint(input: ComputeQuoteFingerprintInput): string {
  return JSON.stringify([
    input.cartId ?? "",
    input.cartVersion,
    (input.appliedCouponCode ?? "").trim().toUpperCase(),
    input.isAuthenticated ? "auth" : "guest",
    input.selectedAddressId ?? "",
    input.contact.recipientName.trim(),
    input.contact.phone.trim(),
    input.address.line1.trim(),
    input.address.line2.trim(),
    input.address.city.trim(),
    input.address.stateCode.trim().toUpperCase(),
    input.address.postalCode.trim(),
    input.address.country.trim().toUpperCase(),
    input.paymentMethod,
  ]);
}

export function isQuoteExpiredAt(quote: CheckoutQuoteResponse | null, nowMs: number): boolean {
  if (!quote?.expiresAt) {
    return false;
  }
  const expiresMs = Date.parse(quote.expiresAt);
  if (Number.isNaN(expiresMs)) {
    return true;
  }
  return nowMs >= expiresMs;
}

export interface EvaluateCheckoutReadinessInput {
  readonly cart: CartSnapshot | null;
  readonly isCartMutating: boolean;
  readonly isAuthenticated: boolean;
  readonly selectedAddressId: string | null;
  readonly contact: CheckoutContactFormValues;
  readonly address: CheckoutAddressFormValues;
  readonly serviceability: CheckoutServiceabilityState;
  readonly paymentMethod: CheckoutPaymentMethod | null;
  readonly quote: CheckoutQuoteResponse | null;
  readonly quoteFingerprint: string | null;
  readonly currentFingerprint: string;
  readonly isQuotePending: boolean;
  readonly nowMs: number;
}

export function evaluateCheckoutReadiness(
  input: EvaluateCheckoutReadinessInput,
): CheckoutReadinessState {
  if (!input.cart || input.cart.items.length === 0) {
    return {
      status: "EMPTY_CART",
      blockingReason: "Add at least one item to your shopping bag before checking out.",
      isQuoteExpired: false,
      handoff: null,
    };
  }

  const cartCheck = canProceedToCheckout(input.cart);
  if (!cartCheck.allowed || input.isCartMutating) {
    return {
      status: "INVALID_CART",
      blockingReason: cartCheck.reason ?? "Shopping bag is updating. Please wait a moment.",
      isQuoteExpired: false,
      handoff: null,
    };
  }

  const contactValidation = validateCheckoutContact(input.contact);
  if (!contactValidation.valid || !contactValidation.normalized) {
    return {
      status: "INCOMPLETE_CONTACT",
      blockingReason: "Complete your contact details (name, email, and 10-digit mobile number).",
      isQuoteExpired: false,
      handoff: null,
    };
  }

  if (input.isAuthenticated && !input.selectedAddressId) {
    const addressValidation = validateCheckoutAddress(input.contact, input.address);
    if (!addressValidation.valid) {
      return {
        status: "INVALID_ADDRESS",
        blockingReason: "Select or enter a valid Indian delivery address.",
        isQuoteExpired: false,
        handoff: null,
      };
    }
  } else if (!input.isAuthenticated) {
    const addressValidation = validateCheckoutAddress(input.contact, input.address);
    if (!addressValidation.valid) {
      return {
        status: "INVALID_ADDRESS",
        blockingReason: "Complete a valid Indian delivery address to calculate shipping and tax.",
        isQuoteExpired: false,
        handoff: null,
      };
    }
  }

  if (
    input.serviceability.status === "UNSERVICEABLE" ||
    input.serviceability.status === "INVALID_PIN"
  ) {
    return {
      status: "UNSERVICEABLE_ADDRESS",
      blockingReason:
        input.serviceability.message ??
        "The entered delivery PIN code is outside our merchant serviceability area.",
      isQuoteExpired: false,
      handoff: null,
    };
  }

  if (!input.paymentMethod) {
    return {
      status: "PAYMENT_SELECTION_REQUIRED",
      blockingReason: "Select a payment method to calculate your checkout quote.",
      isQuoteExpired: false,
      handoff: null,
    };
  }

  if (
    input.paymentMethod === "COD" &&
    input.serviceability.status === "SERVICEABLE" &&
    !input.serviceability.codAvailable
  ) {
    return {
      status: "PAYMENT_SELECTION_REQUIRED",
      blockingReason:
        "Cash on Delivery is unavailable for this PIN code. Choose Online Prepaid payment.",
      isQuoteExpired: false,
      handoff: null,
    };
  }

  if (input.isQuotePending) {
    return {
      status: "QUOTE_PENDING",
      blockingReason: "Calculating authoritative shipping, discounts, and GST totals…",
      isQuoteExpired: false,
      handoff: null,
    };
  }

  if (!input.quote || input.quoteFingerprint !== input.currentFingerprint) {
    return {
      status: "QUOTE_INVALIDATED",
      blockingReason: "Calculate a fresh checkout quote to lock current shipping, coupon, and GST.",
      isQuoteExpired: false,
      handoff: null,
    };
  }

  if (isQuoteExpiredAt(input.quote, input.nowMs)) {
    return {
      status: "QUOTE_EXPIRED",
      blockingReason: "Your 10-minute checkout quote expired. Refresh quote to continue.",
      isQuoteExpired: true,
      handoff: null,
    };
  }

  if (!input.quote.quoteId || !input.quote.cartId || typeof input.quote.cartVersion !== "number") {
    return {
      status: "QUOTE_INVALIDATED",
      blockingReason: "Authoritative quote reference is incomplete. Refresh quote to continue.",
      isQuoteExpired: false,
      handoff: null,
    };
  }

  const grandTotalMinor = readMoneyMinor(input.quote.grandTotalPayable);
  const delivery = input.quote.deliveryAddress;

  return {
    status: "READY_FOR_ORDER_SUBMISSION",
    blockingReason: null,
    isQuoteExpired: false,
    handoff: {
      quoteId: input.quote.quoteId,
      cartId: input.quote.cartId,
      cartVersion: input.quote.cartVersion,
      createdAt: input.quote.createdAt ?? new Date(input.nowMs).toISOString(),
      expiresAt: input.quote.expiresAt ?? new Date(input.nowMs).toISOString(),
      paymentMethod: input.paymentMethod,
      placeOrderRequest: {
        quoteId: input.quote.quoteId,
        contactEmail: contactValidation.normalized.email,
        contactPhone: contactValidation.normalized.phone,
        paymentMethod: input.paymentMethod,
      },
      expectedGrandTotal: {
        amountMinor: grandTotalMinor,
        currency: "INR",
      },
      deliverySummary: {
        recipientName: delivery?.recipientName ?? contactValidation.normalized.recipientName,
        phone: delivery?.phone ?? contactValidation.normalized.phone,
        line1: delivery?.line1 ?? input.address.line1.trim(),
        city: delivery?.city ?? input.address.city.trim(),
        stateCode: delivery?.stateCode ?? input.address.stateCode.trim().toUpperCase(),
        postalCode: delivery?.postalCode ?? input.address.postalCode.trim(),
      },
    },
  };
}
