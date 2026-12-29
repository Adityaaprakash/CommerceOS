import {
  createApiClientConfig,
  createCredentialedRequestInit,
  type CsrfTokenResponse,
  type EmailActionRequest,
  type GenericAcceptedResponse,
  type LoginRequest,
  type MfaEnrollConfirmResponse,
  type MfaEnrollResponse,
  type MfaRecoveryRequest,
  type MfaStepUpResponse,
  type PasswordResetRequest,
  type ProductPageResponse,
  type SelfServiceProvisionRequest,
  type SelfServiceProvisionResponse,
  type SelfServiceSignupAcceptedResponse,
  type SelfServiceSignupRequest,
  type SessionResponse,
  type TotpCodeRequest,
  type VerifyEmailRequest,
  type WorkspaceListResponse,
} from "@commerceos/api-client";
import {
  MerchantApiError,
  normalizeMerchantProblemResponse,
  normalizeMerchantTransportError,
} from "./errors";

export interface MerchantApiClientOptions {
  readonly baseUrl: string;
  readonly fetchImpl?: typeof fetch;
  readonly getCsrfToken?: () => string | null;
  readonly setCsrfToken?: (token: string | null) => void;
  readonly getActiveTenantId?: () => string | null;
  readonly onApiError?: (error: MerchantApiError, path: string, method: string) => void;
  readonly requestTimeoutMs?: number;
}

export interface MerchantRequestOptions {
  readonly method: "GET" | "HEAD" | "POST" | "PUT" | "PATCH" | "DELETE";
  readonly body?: unknown;
  readonly csrfToken?: string;
  readonly includeTenantHeader?: boolean;
  readonly ifMatchVersion?: number | string;
  readonly idempotencyKey?: string;
  readonly signal?: AbortSignal;
  readonly correlationId?: string;
  readonly suppressErrorHook?: boolean;
}

const DEFAULT_REQUEST_TIMEOUT_MS = 15_000;

function generateCorrelationId(): string {
  if (typeof crypto !== "undefined" && typeof crypto.randomUUID === "function") {
    return crypto.randomUUID();
  }
  return `cos-${Date.now()}-${Math.random().toString(16).slice(2, 10)}`;
}

function combineAbortSignals(
  callerSignal: AbortSignal | undefined,
  timeoutMs: number,
): { readonly signal: AbortSignal; readonly cleanup: () => void } {
  const controller = new AbortController();
  const timeoutId = setTimeout(() => {
    controller.abort(new DOMException("Request timed out.", "AbortError"));
  }, timeoutMs);

  const onCallerAbort = () => {
    controller.abort(callerSignal?.reason);
  };

  if (callerSignal) {
    if (callerSignal.aborted) {
      controller.abort(callerSignal.reason);
    } else {
      callerSignal.addEventListener("abort", onCallerAbort, { once: true });
    }
  }

  return {
    signal: controller.signal,
    cleanup: () => {
      clearTimeout(timeoutId);
      callerSignal?.removeEventListener("abort", onCallerAbort);
    },
  };
}

function ensureSafeRelativeApiPath(path: string): string {
  if (!path.startsWith("/") || path.startsWith("//") || path.includes("..")) {
    throw new Error(`Unsafe merchant API path rejected: ${path}`);
  }
  return path;
}

export interface MerchantApiClient {
  readonly baseUrl: string;
  request<T>(path: string, options: MerchantRequestOptions): Promise<T>;
  getCsrfToken(signal?: AbortSignal): Promise<CsrfTokenResponse>;
  getSession(signal?: AbortSignal): Promise<SessionResponse>;
  login(payload: LoginRequest, csrfToken: string, signal?: AbortSignal): Promise<SessionResponse>;
  logout(csrfToken: string, signal?: AbortSignal): Promise<void>;
  verifyEmail(
    payload: VerifyEmailRequest,
    csrfToken: string,
    signal?: AbortSignal,
  ): Promise<GenericAcceptedResponse>;
  resendVerification(
    payload: EmailActionRequest,
    csrfToken: string,
    signal?: AbortSignal,
  ): Promise<GenericAcceptedResponse>;
  requestPasswordReset(
    payload: EmailActionRequest,
    csrfToken: string,
    signal?: AbortSignal,
  ): Promise<GenericAcceptedResponse>;
  resetPassword(
    payload: PasswordResetRequest,
    csrfToken: string,
    signal?: AbortSignal,
  ): Promise<GenericAcceptedResponse>;
  verifyMfaChallenge(
    payload: TotpCodeRequest,
    csrfToken: string,
    signal?: AbortSignal,
  ): Promise<SessionResponse>;
  recoverMfa(
    payload: MfaRecoveryRequest,
    csrfToken: string,
    signal?: AbortSignal,
  ): Promise<SessionResponse>;
  enrollMfa(csrfToken: string, signal?: AbortSignal): Promise<MfaEnrollResponse>;
  confirmMfaEnrollment(
    payload: TotpCodeRequest,
    csrfToken: string,
    signal?: AbortSignal,
  ): Promise<MfaEnrollConfirmResponse>;
  stepUpMfa(
    payload: TotpCodeRequest,
    csrfToken: string,
    signal?: AbortSignal,
  ): Promise<MfaStepUpResponse>;
  listAuthorizedWorkspaces(signal?: AbortSignal): Promise<WorkspaceListResponse>;
  submitSelfServiceSignup(
    payload: SelfServiceSignupRequest,
    idempotencyKey: string,
    csrfToken: string,
    signal?: AbortSignal,
  ): Promise<SelfServiceSignupAcceptedResponse>;
  provisionSelfServiceWorkspace(
    payload: SelfServiceProvisionRequest,
    idempotencyKey: string,
    csrfToken: string,
    signal?: AbortSignal,
  ): Promise<SelfServiceProvisionResponse>;
  listMerchantProducts(
    params?: { readonly limit?: number; readonly cursor?: string },
    signal?: AbortSignal,
  ): Promise<ProductPageResponse>;
}

const INVITATION_ACCEPT_PATH = "/merchant/staff/invitations/accept";

function isTenantScopedMerchantPath(path: string): boolean {
  const pathname = path.split("?")[0] ?? path;
  if (pathname === INVITATION_ACCEPT_PATH) {
    return false;
  }
  return pathname === "/merchant" || pathname.startsWith("/merchant/");
}

function isAuthEndpointPath(path: string): boolean {
  const pathname = path.split("?")[0] ?? path;
  return pathname === "/auth" || pathname.startsWith("/auth/");
}

/**
 * Merchant-specific typed HTTP boundary reusing `@commerceos/api-client` request builders and
 * generated DTOs. Enforces `credentials: "include"`, `cache: "no-store"`, AbortSignal cancellation,
 * in-memory CSRF propagation, and controlled active-tenant `X-Tenant-Id` injection bound strictly
 * to the workspace provider. Never persists credentials or tokens in browser storage and never
 * retries mutations automatically.
 */
export function createMerchantApiClient(options: MerchantApiClientOptions): MerchantApiClient {
  const apiConfig = createApiClientConfig({ baseUrl: options.baseUrl });
  const fetchImpl = options.fetchImpl ?? globalThis.fetch.bind(globalThis);
  const timeoutMs = options.requestTimeoutMs ?? DEFAULT_REQUEST_TIMEOUT_MS;

  async function request<T>(path: string, reqOpts: MerchantRequestOptions): Promise<T> {
    const safePath = ensureSafeRelativeApiPath(path);
    const fullUrl = `${apiConfig.baseUrl}${safePath}`;
    const isSafeMethod = reqOpts.method === "GET" || reqOpts.method === "HEAD";
    const resolvedCsrf = isSafeMethod
      ? undefined
      : (reqOpts.csrfToken ?? options.getCsrfToken?.() ?? undefined);

    const requiresTenant =
      Boolean(reqOpts.includeTenantHeader) || isTenantScopedMerchantPath(safePath);
    let resolvedTenantId: string | undefined;
    if (requiresTenant && !isAuthEndpointPath(safePath)) {
      const candidate = options.getActiveTenantId?.()?.trim() ?? "";
      if (!candidate) {
        const missingTenantError = new MerchantApiError({
          kind: "TENANT_CONTEXT_INVALID",
          status: 400,
          code: "TENANT_SELECTION_REQUIRED",
          title: "Workspace selection required",
          detail: "Select an active merchant workspace before making this request.",
          retryable: false,
        });
        if (!reqOpts.suppressErrorHook) {
          options.onApiError?.(missingTenantError, safePath, reqOpts.method);
        }
        throw missingTenantError;
      }
      resolvedTenantId = candidate;
    }

    const requestInit = createCredentialedRequestInit({
      method: reqOpts.method,
      csrfToken: resolvedCsrf,
      tenantId: resolvedTenantId,
      ifMatchVersion: reqOpts.ifMatchVersion,
      idempotencyKey: reqOpts.idempotencyKey,
      body: reqOpts.body,
      headers: {
        Accept: "application/json",
        "X-Request-Id": reqOpts.correlationId ?? generateCorrelationId(),
      },
    });

    const { signal, cleanup } = combineAbortSignals(reqOpts.signal, timeoutMs);
    let response: Response;
    try {
      response = await fetchImpl(fullUrl, {
        ...requestInit,
        signal,
      });
    } catch (error) {
      const normalized = normalizeMerchantTransportError(error);
      if (!reqOpts.suppressErrorHook) {
        options.onApiError?.(normalized, safePath, reqOpts.method);
      }
      throw normalized;
    } finally {
      cleanup();
    }

    if (response.status === 204) {
      return undefined as T;
    }

    const contentType = (response.headers.get("content-type") ?? "").toLowerCase();
    const isJson = contentType.includes("json");
    let parsedBody: unknown = null;
    if (isJson) {
      try {
        parsedBody = await response.json();
      } catch {
        parsedBody = null;
      }
    }

    if (!response.ok) {
      const normalized = normalizeMerchantProblemResponse(
        response.status,
        parsedBody,
        response.headers.get("retry-after"),
      );
      if (!reqOpts.suppressErrorHook) {
        options.onApiError?.(normalized, safePath, reqOpts.method);
      }
      throw normalized;
    }

    if (!isJson) {
      const unexpected = new MerchantApiError({
        kind: "SERVER_ERROR",
        status: response.status,
        code: "UNEXPECTED_RESPONSE_FORMAT",
        title: "Unexpected server response",
        detail: "The server returned an unexpected response format.",
        retryable: false,
      });
      if (!reqOpts.suppressErrorHook) {
        options.onApiError?.(unexpected, safePath, reqOpts.method);
      }
      throw unexpected;
    }

    if (parsedBody && typeof parsedBody === "object" && "csrfToken" in parsedBody) {
      const maybeToken = (parsedBody as { csrfToken?: unknown }).csrfToken;
      if (typeof maybeToken === "string" && maybeToken.trim().length > 0) {
        options.setCsrfToken?.(maybeToken.trim());
      }
    }

    return parsedBody as T;
  }

  return {
    baseUrl: apiConfig.baseUrl,
    request,
    getCsrfToken: (signal) =>
      request<CsrfTokenResponse>("/auth/csrf", { method: "GET", signal, suppressErrorHook: true }),
    getSession: (signal) =>
      request<SessionResponse>("/auth/session", {
        method: "GET",
        signal,
        suppressErrorHook: true,
      }),
    login: (payload, csrfToken, signal) =>
      request<SessionResponse>("/auth/login", {
        method: "POST",
        body: payload,
        csrfToken,
        signal,
        suppressErrorHook: true,
      }),
    logout: (csrfToken, signal) =>
      request<void>("/auth/logout", {
        method: "POST",
        csrfToken,
        signal,
        suppressErrorHook: true,
      }),
    verifyEmail: (payload, csrfToken, signal) =>
      request<GenericAcceptedResponse>("/auth/verify-email", {
        method: "POST",
        body: payload,
        csrfToken,
        signal,
        suppressErrorHook: true,
      }),
    resendVerification: (payload, csrfToken, signal) =>
      request<GenericAcceptedResponse>("/auth/verify-email/resend", {
        method: "POST",
        body: payload,
        csrfToken,
        signal,
        suppressErrorHook: true,
      }),
    requestPasswordReset: (payload, csrfToken, signal) =>
      request<GenericAcceptedResponse>("/auth/password/reset-request", {
        method: "POST",
        body: payload,
        csrfToken,
        signal,
        suppressErrorHook: true,
      }),
    resetPassword: (payload, csrfToken, signal) =>
      request<GenericAcceptedResponse>("/auth/password/reset", {
        method: "POST",
        body: payload,
        csrfToken,
        signal,
        suppressErrorHook: true,
      }),
    verifyMfaChallenge: (payload, csrfToken, signal) =>
      request<SessionResponse>("/auth/mfa/verify", {
        method: "POST",
        body: payload,
        csrfToken,
        signal,
        suppressErrorHook: true,
      }),
    recoverMfa: (payload, csrfToken, signal) =>
      request<SessionResponse>("/auth/mfa/recovery", {
        method: "POST",
        body: payload,
        csrfToken,
        signal,
        suppressErrorHook: true,
      }),
    enrollMfa: (csrfToken, signal) =>
      request<MfaEnrollResponse>("/auth/mfa/enroll", {
        method: "POST",
        csrfToken,
        signal,
        suppressErrorHook: true,
      }),
    confirmMfaEnrollment: (payload, csrfToken, signal) =>
      request<MfaEnrollConfirmResponse>("/auth/mfa/enroll/confirm", {
        method: "POST",
        body: payload,
        csrfToken,
        signal,
        suppressErrorHook: true,
      }),
    stepUpMfa: (payload, csrfToken, signal) =>
      request<MfaStepUpResponse>("/auth/mfa/step-up", {
        method: "POST",
        body: payload,
        csrfToken,
        signal,
        suppressErrorHook: true,
      }),
    listAuthorizedWorkspaces: (signal) =>
      request<WorkspaceListResponse>("/auth/workspaces", {
        method: "GET",
        signal,
      }),
    submitSelfServiceSignup: (payload, idempotencyKey, csrfToken, signal) =>
      request<SelfServiceSignupAcceptedResponse>("/platform/signup", {
        method: "POST",
        body: payload,
        idempotencyKey,
        csrfToken,
        signal,
        suppressErrorHook: true,
      }),
    provisionSelfServiceWorkspace: (payload, idempotencyKey, csrfToken, signal) =>
      request<SelfServiceProvisionResponse>("/platform/signup/provision", {
        method: "POST",
        body: payload,
        idempotencyKey,
        csrfToken,
        signal,
        suppressErrorHook: true,
      }),
    listMerchantProducts: (params, signal) => {
      const search = new URLSearchParams();
      if (params?.limit !== undefined) {
        search.set("limit", String(params.limit));
      }
      if (params?.cursor) {
        search.set("cursor", params.cursor);
      }
      const qs = search.toString();
      return request<ProductPageResponse>(qs ? `/merchant/products?${qs}` : "/merchant/products", {
        method: "GET",
        includeTenantHeader: true,
        signal,
      });
    },
  };
}
