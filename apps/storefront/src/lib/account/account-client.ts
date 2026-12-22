import {
  createApiClientConfig,
  createCredentialedRequestInit,
  type CreateCustomerAddressRequest,
  type CsrfTokenResponse,
  type CustomerAddressListResponse,
  type CustomerAddressResponse,
  type CustomerProfileResponse,
  type UpdateCustomerAddressRequest,
  type UpdateCustomerProfileRequest,
} from "@commerceos/api-client";
import { getPublicStorefrontEnv } from "../config/env.public";
import {
  createMalformedResponseError,
  isJsonMediaType,
  normalizeProblemDetails,
  normalizeTransportFailure,
} from "../api/errors";

export interface BrowserAccountClientOptions {
  readonly basePath?: string;
  readonly timeoutMs?: number;
  readonly fetchImpl?: typeof fetch;
}

export interface BrowserAccountClient {
  readonly basePath: string;
  getCsrfToken(signal?: AbortSignal): Promise<CsrfTokenResponse>;
  getProfile(signal?: AbortSignal): Promise<CustomerProfileResponse>;
  updateProfile(
    payload: UpdateCustomerProfileRequest,
    ifMatchVersion: number,
    csrfToken: string,
    signal?: AbortSignal,
  ): Promise<CustomerProfileResponse>;
  listAddresses(signal?: AbortSignal): Promise<CustomerAddressListResponse>;
  getAddress(addressId: string, signal?: AbortSignal): Promise<CustomerAddressResponse>;
  createAddress(
    payload: CreateCustomerAddressRequest,
    csrfToken: string,
    signal?: AbortSignal,
  ): Promise<CustomerAddressResponse>;
  updateAddress(
    addressId: string,
    payload: UpdateCustomerAddressRequest,
    ifMatchVersion: number,
    csrfToken: string,
    signal?: AbortSignal,
  ): Promise<CustomerAddressResponse>;
  deleteAddress(addressId: string, csrfToken: string, signal?: AbortSignal): Promise<void>;
}

const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
const DEFAULT_ACCOUNT_TIMEOUT_MS = 10_000;

function normalizeSameOriginPath(path: string): string {
  const trimmed = path.trim();
  if (
    !trimmed.startsWith("/") ||
    trimmed.startsWith("//") ||
    trimmed.includes("://") ||
    trimmed.includes("\\")
  ) {
    throw new Error("Browser account client only permits safe same-origin relative paths.");
  }
  return trimmed;
}

function assertPositiveVersion(version: number): string {
  if (!Number.isSafeInteger(version) || version < 1) {
    throw new Error("A valid positive numeric version is required for account updates.");
  }
  return String(version);
}

export function createBrowserAccountClient(
  options: BrowserAccountClientOptions = {},
): BrowserAccountClient {
  const publicEnv = getPublicStorefrontEnv();
  const safeBasePath = normalizeSameOriginPath(options.basePath ?? publicEnv.apiBasePath);
  const config = createApiClientConfig({ baseUrl: safeBasePath });
  const timeoutMs = Math.min(
    Math.max(options.timeoutMs ?? DEFAULT_ACCOUNT_TIMEOUT_MS, 250),
    30_000,
  );
  const fetchFn = options.fetchImpl ?? fetch;

  async function executeRequest<T>(
    relativePath: string,
    init: RequestInit,
    externalSignal?: AbortSignal,
    expectNoContent = false,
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

      if (expectNoContent && response.status === 204) {
        return undefined as T;
      }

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
      } else if (response.ok && !expectNoContent) {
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
    getProfile(signal?: AbortSignal): Promise<CustomerProfileResponse> {
      return executeRequest<CustomerProfileResponse>(
        "/account/profile",
        createCredentialedRequestInit({ method: "GET" }),
        signal,
      );
    },
    updateProfile(
      payload: UpdateCustomerProfileRequest,
      ifMatchVersion: number,
      csrfToken: string,
      signal?: AbortSignal,
    ): Promise<CustomerProfileResponse> {
      const baseInit = createCredentialedRequestInit({
        method: "PATCH",
        csrfToken,
        body: payload,
      });
      const headers = new Headers(baseInit.headers);
      headers.set("If-Match", assertPositiveVersion(ifMatchVersion));
      return executeRequest<CustomerProfileResponse>(
        "/account/profile",
        { ...baseInit, headers },
        signal,
      );
    },
    listAddresses(signal?: AbortSignal): Promise<CustomerAddressListResponse> {
      return executeRequest<CustomerAddressListResponse>(
        "/account/addresses",
        createCredentialedRequestInit({ method: "GET" }),
        signal,
      );
    },
    getAddress(addressId: string, signal?: AbortSignal): Promise<CustomerAddressResponse> {
      const normalized = addressId.trim().toLowerCase();
      if (!UUID_RE.test(normalized)) {
        return Promise.reject(new Error("Invalid address identifier."));
      }
      return executeRequest<CustomerAddressResponse>(
        `/account/addresses/${encodeURIComponent(normalized)}`,
        createCredentialedRequestInit({ method: "GET" }),
        signal,
      );
    },
    createAddress(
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
    updateAddress(
      addressId: string,
      payload: UpdateCustomerAddressRequest,
      ifMatchVersion: number,
      csrfToken: string,
      signal?: AbortSignal,
    ): Promise<CustomerAddressResponse> {
      const normalized = addressId.trim().toLowerCase();
      if (!UUID_RE.test(normalized)) {
        return Promise.reject(new Error("Invalid address identifier."));
      }
      const baseInit = createCredentialedRequestInit({
        method: "PATCH",
        csrfToken,
        body: payload,
      });
      const headers = new Headers(baseInit.headers);
      headers.set("If-Match", assertPositiveVersion(ifMatchVersion));
      return executeRequest<CustomerAddressResponse>(
        `/account/addresses/${encodeURIComponent(normalized)}`,
        { ...baseInit, headers },
        signal,
      );
    },
    deleteAddress(addressId: string, csrfToken: string, signal?: AbortSignal): Promise<void> {
      const normalized = addressId.trim().toLowerCase();
      if (!UUID_RE.test(normalized)) {
        return Promise.reject(new Error("Invalid address identifier."));
      }
      return executeRequest<void>(
        `/account/addresses/${encodeURIComponent(normalized)}`,
        createCredentialedRequestInit({
          method: "DELETE",
          csrfToken,
        }),
        signal,
        true,
      );
    },
  };
}
