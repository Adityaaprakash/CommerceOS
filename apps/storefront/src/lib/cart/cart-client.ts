import {
  createApiClientConfig,
  createCredentialedRequestInit,
  type AddCartItemRequest,
  type ApplyCartCouponRequest,
  type CartResponse,
  type CsrfTokenResponse,
  type UpdateCartItemQuantityRequest,
} from "@commerceos/api-client";
import { getPublicStorefrontEnv } from "../config/env.public";
import {
  createMalformedResponseError,
  isJsonMediaType,
  normalizeProblemDetails,
  normalizeTransportFailure,
} from "../api/errors";

export interface BrowserCartClientOptions {
  readonly basePath?: string;
  readonly timeoutMs?: number;
  readonly fetchImpl?: typeof fetch;
}

export interface BrowserCartClient {
  readonly basePath: string;
  getCart(signal?: AbortSignal): Promise<CartResponse>;
  getCsrfToken(signal?: AbortSignal): Promise<CsrfTokenResponse>;
  addItem(
    payload: AddCartItemRequest,
    csrfToken: string,
    signal?: AbortSignal,
  ): Promise<CartResponse>;
  updateItemQuantity(
    itemId: string,
    cartVersion: number,
    payload: UpdateCartItemQuantityRequest,
    csrfToken: string,
    signal?: AbortSignal,
  ): Promise<CartResponse>;
  removeItem(
    itemId: string,
    cartVersion: number | null,
    csrfToken: string,
    signal?: AbortSignal,
  ): Promise<CartResponse>;
  applyCoupon(
    payload: ApplyCartCouponRequest,
    csrfToken: string,
    signal?: AbortSignal,
  ): Promise<CartResponse>;
  removeCoupon(csrfToken: string, signal?: AbortSignal): Promise<CartResponse>;
  clearCart(csrfToken: string, signal?: AbortSignal): Promise<CartResponse>;
  mergeGuestCart(csrfToken: string, signal?: AbortSignal): Promise<CartResponse>;
}

const DEFAULT_CART_TIMEOUT_MS = 8000;
const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

function normalizeSameOriginPath(path: string): string {
  const trimmed = path.trim();
  if (
    !trimmed.startsWith("/") ||
    trimmed.startsWith("//") ||
    trimmed.includes("://") ||
    trimmed.includes("\\")
  ) {
    throw new Error("Browser cart client only permits safe same-origin relative paths.");
  }
  return trimmed;
}

function assertValidItemId(itemId: string): string {
  const trimmed = itemId.trim().toLowerCase();
  if (!UUID_RE.test(trimmed)) {
    throw new Error("Invalid cart item identifier.");
  }
  return trimmed;
}

/**
 * Browser-safe same-origin BFF client for cart reads and CSRF/If-Match protected mutations.
 * Never attaches `X-Tenant-Id`, never stores credentials in Web Storage, and never auto-retries mutations.
 */
export function createBrowserCartClient(options: BrowserCartClientOptions = {}): BrowserCartClient {
  const publicEnv = getPublicStorefrontEnv();
  const safeBasePath = normalizeSameOriginPath(options.basePath ?? publicEnv.apiBasePath);
  const config = createApiClientConfig({ baseUrl: safeBasePath });
  const timeoutMs = Math.min(Math.max(options.timeoutMs ?? DEFAULT_CART_TIMEOUT_MS, 250), 30_000);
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
    getCart(signal?: AbortSignal): Promise<CartResponse> {
      return executeRequest<CartResponse>(
        "/cart",
        createCredentialedRequestInit({ method: "GET" }),
        signal,
      );
    },
    getCsrfToken(signal?: AbortSignal): Promise<CsrfTokenResponse> {
      return executeRequest<CsrfTokenResponse>(
        "/auth/csrf",
        createCredentialedRequestInit({ method: "GET" }),
        signal,
      );
    },
    addItem(
      payload: AddCartItemRequest,
      csrfToken: string,
      signal?: AbortSignal,
    ): Promise<CartResponse> {
      return executeRequest<CartResponse>(
        "/cart/items",
        createCredentialedRequestInit({
          method: "POST",
          csrfToken,
          body: payload,
        }),
        signal,
      );
    },
    updateItemQuantity(
      itemId: string,
      cartVersion: number,
      payload: UpdateCartItemQuantityRequest,
      csrfToken: string,
      signal?: AbortSignal,
    ): Promise<CartResponse> {
      const validId = assertValidItemId(itemId);
      if (!Number.isSafeInteger(cartVersion) || cartVersion < 1) {
        throw new Error("A valid positive cart version is required for quantity updates.");
      }
      return executeRequest<CartResponse>(
        `/cart/items/${validId}`,
        createCredentialedRequestInit({
          method: "PATCH",
          csrfToken,
          ifMatchVersion: cartVersion,
          body: payload,
        }),
        signal,
      );
    },
    removeItem(
      itemId: string,
      cartVersion: number | null,
      csrfToken: string,
      signal?: AbortSignal,
    ): Promise<CartResponse> {
      const validId = assertValidItemId(itemId);
      return executeRequest<CartResponse>(
        `/cart/items/${validId}`,
        createCredentialedRequestInit({
          method: "DELETE",
          csrfToken,
          ...(cartVersion !== null && Number.isSafeInteger(cartVersion) && cartVersion >= 1
            ? { ifMatchVersion: cartVersion }
            : {}),
        }),
        signal,
      );
    },
    applyCoupon(
      payload: ApplyCartCouponRequest,
      csrfToken: string,
      signal?: AbortSignal,
    ): Promise<CartResponse> {
      return executeRequest<CartResponse>(
        "/cart/coupon",
        createCredentialedRequestInit({
          method: "PUT",
          csrfToken,
          body: payload,
        }),
        signal,
      );
    },
    removeCoupon(csrfToken: string, signal?: AbortSignal): Promise<CartResponse> {
      return executeRequest<CartResponse>(
        "/cart/coupon",
        createCredentialedRequestInit({
          method: "DELETE",
          csrfToken,
        }),
        signal,
      );
    },
    clearCart(csrfToken: string, signal?: AbortSignal): Promise<CartResponse> {
      return executeRequest<CartResponse>(
        "/cart",
        createCredentialedRequestInit({
          method: "DELETE",
          csrfToken,
        }),
        signal,
      );
    },
    mergeGuestCart(csrfToken: string, signal?: AbortSignal): Promise<CartResponse> {
      return executeRequest<CartResponse>(
        "/cart/merge",
        createCredentialedRequestInit({
          method: "POST",
          csrfToken,
        }),
        signal,
      );
    },
  };
}
