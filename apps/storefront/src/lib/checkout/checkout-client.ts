import {
  createApiClientConfig,
  createCredentialedRequestInit,
  type CheckoutQuoteResponse,
  type CreateCheckoutQuoteRequest,
  type CreateCustomerAddressRequest,
  type CsrfTokenResponse,
  type CustomerAddressListResponse,
  type CustomerAddressResponse,
  type CustomerProfileResponse,
  type InitiatePaymentRequest,
  type OrderPlacementResponse,
  type PaymentAttemptResponse,
  type PaymentVerificationResponse,
  type PlaceOrderRequest,
  type ServiceabilityResponse,
  type VerifyPaymentRequest,
} from "@commerceos/api-client";
import { getPublicStorefrontEnv } from "../config/env.public";
import {
  createMalformedResponseError,
  isJsonMediaType,
  normalizeProblemDetails,
  normalizeTransportFailure,
} from "../api/errors";
import { validatePinFormat } from "./checkout-validation";

export interface BrowserCheckoutClientOptions {
  readonly basePath?: string;
  readonly timeoutMs?: number;
  readonly fetchImpl?: typeof fetch;
}

export interface BrowserCheckoutClient {
  readonly basePath: string;
  getCsrfToken(signal?: AbortSignal): Promise<CsrfTokenResponse>;
  checkServiceability(postalCode: string, signal?: AbortSignal): Promise<ServiceabilityResponse>;
  createQuote(
    payload: CreateCheckoutQuoteRequest,
    csrfToken: string,
    signal?: AbortSignal,
  ): Promise<CheckoutQuoteResponse>;
  getAccountProfile(signal?: AbortSignal): Promise<CustomerProfileResponse>;
  listAccountAddresses(signal?: AbortSignal): Promise<CustomerAddressListResponse>;
  createAccountAddress(
    payload: CreateCustomerAddressRequest,
    csrfToken: string,
    signal?: AbortSignal,
  ): Promise<CustomerAddressResponse>;
  placeOrder(
    payload: PlaceOrderRequest,
    csrfToken: string,
    idempotencyKey: string,
    signal?: AbortSignal,
  ): Promise<OrderPlacementResponse>;
  getOrderStatus(orderId: string, signal?: AbortSignal): Promise<OrderPlacementResponse>;
  initiatePaymentAttempt(
    orderId: string,
    csrfToken: string,
    idempotencyKey: string,
    payload?: InitiatePaymentRequest,
    signal?: AbortSignal,
  ): Promise<PaymentAttemptResponse>;
  verifyPayment(
    payload: VerifyPaymentRequest,
    csrfToken: string,
    signal?: AbortSignal,
  ): Promise<PaymentVerificationResponse>;
}

const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

const DEFAULT_CHECKOUT_TIMEOUT_MS = 10_000;

function normalizeSameOriginPath(path: string): string {
  const trimmed = path.trim();
  if (
    !trimmed.startsWith("/") ||
    trimmed.startsWith("//") ||
    trimmed.includes("://") ||
    trimmed.includes("\\")
  ) {
    throw new Error("Browser checkout client only permits safe same-origin relative paths.");
  }
  return trimmed;
}

/**
 * Browser-safe same-origin BFF client for checkout preparation: serviceability checks,
 * quote generation, and optional authenticated shopper profile/address lookup.
 * Never places orders, never loads payment gateways, and never auto-retries mutations.
 */
export function createBrowserCheckoutClient(
  options: BrowserCheckoutClientOptions = {},
): BrowserCheckoutClient {
  const publicEnv = getPublicStorefrontEnv();
  const safeBasePath = normalizeSameOriginPath(options.basePath ?? publicEnv.apiBasePath);
  const config = createApiClientConfig({ baseUrl: safeBasePath });
  const timeoutMs = Math.min(
    Math.max(options.timeoutMs ?? DEFAULT_CHECKOUT_TIMEOUT_MS, 250),
    30_000,
  );
  const fetchFn = options.fetchImpl ?? fetch;

  async function executeRequest<T>(
    relativePath: string,
    init: RequestInit,
    externalSignal?: AbortSignal,
  ): Promise<T> {
    const safePath = normalizeSameOriginPath(relativePath);
    const url = `${config.baseUrl}${safePath}`;
    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), timeoutMs);
    const onExternalAbort = () => controller.abort();

    if (externalSignal) {
      if (externalSignal.aborted) {
        clearTimeout(timer);
        controller.abort();
      } else {
        externalSignal.addEventListener("abort", onExternalAbort, { once: true });
      }
    }

    try {
      const response = await fetchFn(url, {
        ...init,
        signal: controller.signal,
      });

      const contentType = response.headers.get("content-type");
      let payload: unknown = null;
      if (isJsonMediaType(contentType)) {
        const text = await response.text();
        if (text.length > 0) {
          try {
            payload = JSON.parse(text) as unknown;
          } catch {
            if (response.ok) {
              throw createMalformedResponseError();
            }
          }
        }
      } else if (response.ok) {
        throw createMalformedResponseError();
      }

      if (!response.ok) {
        throw normalizeProblemDetails(response.status, payload, response.headers);
      }

      return payload as T;
    } catch (error) {
      throw normalizeTransportFailure(error);
    } finally {
      clearTimeout(timer);
      externalSignal?.removeEventListener("abort", onExternalAbort);
    }
  }

  return {
    basePath: config.baseUrl,
    getCsrfToken(signal?: AbortSignal): Promise<CsrfTokenResponse> {
      return executeRequest<CsrfTokenResponse>(
        "/auth/csrf",
        createCredentialedRequestInit({ method: "GET" }),
        signal,
      );
    },
    checkServiceability(postalCode: string, signal?: AbortSignal): Promise<ServiceabilityResponse> {
      const check = validatePinFormat(postalCode);
      if (!check.valid) {
        return Promise.reject(new Error(check.error ?? "Invalid postal code."));
      }
      return executeRequest<ServiceabilityResponse>(
        `/storefront/serviceability?postalCode=${encodeURIComponent(check.pin)}`,
        {
          method: "GET",
          cache: "no-store",
        },
        signal,
      );
    },
    createQuote(
      payload: CreateCheckoutQuoteRequest,
      csrfToken: string,
      signal?: AbortSignal,
    ): Promise<CheckoutQuoteResponse> {
      return executeRequest<CheckoutQuoteResponse>(
        "/checkout/quote",
        createCredentialedRequestInit({
          method: "POST",
          csrfToken,
          body: payload,
        }),
        signal,
      );
    },
    getAccountProfile(signal?: AbortSignal): Promise<CustomerProfileResponse> {
      return executeRequest<CustomerProfileResponse>(
        "/account/profile",
        createCredentialedRequestInit({ method: "GET" }),
        signal,
      );
    },
    listAccountAddresses(signal?: AbortSignal): Promise<CustomerAddressListResponse> {
      return executeRequest<CustomerAddressListResponse>(
        "/account/addresses",
        createCredentialedRequestInit({ method: "GET" }),
        signal,
      );
    },
    createAccountAddress(
      payload: CreateCustomerAddressRequest,
      csrfToken: string,
      signal?: AbortSignal,
    ): Promise<CustomerAddressResponse> {
      return executeRequest<CustomerAddressResponse>(
        "/account/addresses",
        createCredentialedRequestInit({
          method: "POST",
          csrfToken,
          body: payload,
        }),
        signal,
      );
    },
    placeOrder(
      payload: PlaceOrderRequest,
      csrfToken: string,
      idempotencyKey: string,
      signal?: AbortSignal,
    ): Promise<OrderPlacementResponse> {
      return executeRequest<OrderPlacementResponse>(
        "/checkout/orders",
        createCredentialedRequestInit({
          method: "POST",
          csrfToken,
          idempotencyKey,
          body: payload,
        }),
        signal,
      );
    },
    getOrderStatus(orderId: string, signal?: AbortSignal): Promise<OrderPlacementResponse> {
      const normalizedOrderId = orderId.trim().toLowerCase();
      if (!UUID_RE.test(normalizedOrderId)) {
        return Promise.reject(new Error("Invalid order identifier."));
      }
      return executeRequest<OrderPlacementResponse>(
        `/checkout/orders/${encodeURIComponent(normalizedOrderId)}/status`,
        createCredentialedRequestInit({ method: "GET" }),
        signal,
      );
    },
    initiatePaymentAttempt(
      orderId: string,
      csrfToken: string,
      idempotencyKey: string,
      payload: InitiatePaymentRequest = {},
      signal?: AbortSignal,
    ): Promise<PaymentAttemptResponse> {
      const normalizedOrderId = orderId.trim().toLowerCase();
      if (!UUID_RE.test(normalizedOrderId)) {
        return Promise.reject(new Error("Invalid order identifier."));
      }
      return executeRequest<PaymentAttemptResponse>(
        `/checkout/orders/${encodeURIComponent(normalizedOrderId)}/payment-attempts`,
        createCredentialedRequestInit({
          method: "POST",
          csrfToken,
          idempotencyKey,
          body: payload,
        }),
        signal,
      );
    },
    verifyPayment(
      payload: VerifyPaymentRequest,
      csrfToken: string,
      signal?: AbortSignal,
    ): Promise<PaymentVerificationResponse> {
      if (!UUID_RE.test(payload.attemptId.trim().toLowerCase())) {
        return Promise.reject(new Error("Invalid payment attempt identifier."));
      }
      return executeRequest<PaymentVerificationResponse>(
        "/payments/verify",
        createCredentialedRequestInit({
          method: "POST",
          csrfToken,
          body: payload,
        }),
        signal,
      );
    },
  };
}
