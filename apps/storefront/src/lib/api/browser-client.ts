import {
  buildStorefrontProductsQuery,
  createApiClientConfig,
  createCredentialedRequestInit,
  createPublicStorefrontRequestInit,
  type CsrfTokenResponse,
  type EmailActionRequest,
  type GenericAcceptedResponse,
  type LoginRequest,
  type PasswordResetRequest,
  type PublicProductPage,
  type PublicSearchSuggestion,
  type RegisterRequest,
  type SessionResponse,
  type StorefrontConfigResponse,
  type StorefrontProductSearchParams,
  type VerifyEmailRequest,
} from "@commerceos/api-client";
import { getPublicStorefrontEnv } from "../config/env.public";
import {
  createMalformedResponseError,
  isJsonMediaType,
  normalizeProblemDetails,
  normalizeTransportFailure,
} from "./errors";

export interface BrowserStorefrontClientOptions {
  readonly basePath?: string;
  readonly timeoutMs?: number;
  readonly fetchImpl?: typeof fetch;
}

export interface StorefrontSearchSuggestParams {
  readonly q: string;
  readonly limit?: number;
  readonly signal?: AbortSignal;
}

export interface BrowserStorefrontClient {
  readonly basePath: string;
  getPublicConfig(): Promise<StorefrontConfigResponse>;
  searchPublicProducts(params?: StorefrontProductSearchParams): Promise<PublicProductPage>;
  suggestPublicProducts(
    params: StorefrontSearchSuggestParams,
  ): Promise<readonly PublicSearchSuggestion[]>;
  getCsrfToken(): Promise<CsrfTokenResponse>;
  getSession(): Promise<SessionResponse>;
  register(payload: RegisterRequest, csrfToken: string): Promise<GenericAcceptedResponse>;
  verifyEmail(payload: VerifyEmailRequest, csrfToken: string): Promise<GenericAcceptedResponse>;
  resendVerification(
    payload: EmailActionRequest,
    csrfToken: string,
  ): Promise<GenericAcceptedResponse>;
  requestPasswordReset(
    payload: EmailActionRequest,
    csrfToken: string,
  ): Promise<GenericAcceptedResponse>;
  resetPassword(payload: PasswordResetRequest, csrfToken: string): Promise<GenericAcceptedResponse>;
  login(payload: LoginRequest, csrfToken: string): Promise<SessionResponse>;
  logout(csrfToken: string): Promise<void>;
}

const DEFAULT_BROWSER_TIMEOUT_MS = 8000;

function normalizeSameOriginPath(path: string): string {
  const trimmed = path.trim();
  if (
    !trimmed.startsWith("/") ||
    trimmed.startsWith("//") ||
    trimmed.includes("://") ||
    trimmed.includes("\\")
  ) {
    throw new Error("Browser storefront client only permits safe same-origin relative paths.");
  }
  return trimmed;
}

/**
 * Browser-safe same-origin BFF client for public reads and credentialed shopper session endpoints.
 * Never attaches `X-Tenant-Id`, never stores tokens in Web Storage, and never auto-retries mutations.
 */
export function createBrowserStorefrontClient(
  options: BrowserStorefrontClientOptions = {},
): BrowserStorefrontClient {
  const publicEnv = getPublicStorefrontEnv();
  const safeBasePath = normalizeSameOriginPath(options.basePath ?? publicEnv.apiBasePath);
  const config = createApiClientConfig({ baseUrl: safeBasePath });
  const timeoutMs = Math.min(
    Math.max(options.timeoutMs ?? DEFAULT_BROWSER_TIMEOUT_MS, 250),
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

      if (response.status === 204) {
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
    getPublicConfig(): Promise<StorefrontConfigResponse> {
      return executeRequest<StorefrontConfigResponse>(
        "/storefront/config",
        createPublicStorefrontRequestInit(),
      );
    },
    searchPublicProducts(params: StorefrontProductSearchParams = {}): Promise<PublicProductPage> {
      const query = buildStorefrontProductsQuery(params);
      const suffix = query ? `/storefront/products?${query}` : "/storefront/products";
      return executeRequest<PublicProductPage>(suffix, createPublicStorefrontRequestInit());
    },
    suggestPublicProducts(
      params: StorefrontSearchSuggestParams,
    ): Promise<readonly PublicSearchSuggestion[]> {
      const qs = new URLSearchParams();
      qs.set("q", params.q.trim());
      if (params.limit !== undefined) {
        qs.set("limit", String(params.limit));
      }
      return executeRequest<readonly PublicSearchSuggestion[]>(
        `/storefront/search/suggestions?${qs.toString()}`,
        createPublicStorefrontRequestInit(),
        params.signal,
      );
    },
    getCsrfToken(): Promise<CsrfTokenResponse> {
      return executeRequest<CsrfTokenResponse>(
        "/auth/csrf",
        createCredentialedRequestInit({ method: "GET" }),
      );
    },
    getSession(): Promise<SessionResponse> {
      return executeRequest<SessionResponse>(
        "/auth/session",
        createCredentialedRequestInit({ method: "GET" }),
      );
    },
    register(payload: RegisterRequest, csrfToken: string): Promise<GenericAcceptedResponse> {
      return executeRequest<GenericAcceptedResponse>(
        "/auth/register",
        createCredentialedRequestInit({
          method: "POST",
          csrfToken,
          body: payload,
        }),
      );
    },
    verifyEmail(payload: VerifyEmailRequest, csrfToken: string): Promise<GenericAcceptedResponse> {
      return executeRequest<GenericAcceptedResponse>(
        "/auth/verify-email",
        createCredentialedRequestInit({
          method: "POST",
          csrfToken,
          body: payload,
        }),
      );
    },
    resendVerification(
      payload: EmailActionRequest,
      csrfToken: string,
    ): Promise<GenericAcceptedResponse> {
      return executeRequest<GenericAcceptedResponse>(
        "/auth/verify-email/resend",
        createCredentialedRequestInit({
          method: "POST",
          csrfToken,
          body: payload,
        }),
      );
    },
    requestPasswordReset(
      payload: EmailActionRequest,
      csrfToken: string,
    ): Promise<GenericAcceptedResponse> {
      return executeRequest<GenericAcceptedResponse>(
        "/auth/password/reset-request",
        createCredentialedRequestInit({
          method: "POST",
          csrfToken,
          body: payload,
        }),
      );
    },
    resetPassword(
      payload: PasswordResetRequest,
      csrfToken: string,
    ): Promise<GenericAcceptedResponse> {
      return executeRequest<GenericAcceptedResponse>(
        "/auth/password/reset",
        createCredentialedRequestInit({
          method: "POST",
          csrfToken,
          body: payload,
        }),
      );
    },
    login(payload: LoginRequest, csrfToken: string): Promise<SessionResponse> {
      return executeRequest<SessionResponse>(
        "/auth/login",
        createCredentialedRequestInit({
          method: "POST",
          csrfToken,
          body: payload,
        }),
      );
    },
    logout(csrfToken: string): Promise<void> {
      return executeRequest<void>(
        "/auth/logout",
        createCredentialedRequestInit({
          method: "POST",
          csrfToken,
        }),
      );
    },
  };
}
