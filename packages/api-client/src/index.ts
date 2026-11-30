/**
 * OpenAPI TypeScript client boundary.
 * Generated endpoint types and contracts are re-exported from `./generated`.
 */

export type {
  ClientOptions as OpenApiClientOptions,
  CsrfTokenResponse,
  EmailActionRequest,
  GenericAcceptedResponse,
  LoginRequest,
  MfaEnrollConfirmResponse,
  MfaEnrollResponse,
  MfaRecoveryRequest,
  MfaStepUpResponse,
  PasswordResetRequest,
  RecoveryCodesResponse,
  RegisterRequest,
  SessionResponse,
  TotpCodeRequest,
  VerifyEmailRequest,
} from "./generated";

export const CSRF_HEADER_NAME = "X-CSRF-Token" as const;

export interface MinorMoney {
  readonly amountMinor: number;
  readonly currency: "INR";
}

export interface ProblemViolation {
  readonly pointer: string;
  readonly message: string;
}

export interface ProblemDetails {
  readonly type: string;
  readonly title: string;
  readonly status: number;
  readonly detail: string;
  readonly instance: string;
  readonly code: string;
  readonly traceId: string;
  readonly violations: readonly ProblemViolation[];
}

export interface ApiClientConfig {
  readonly baseUrl: string;
  readonly tenantId?: string;
}

export function createApiClientConfig(config: ApiClientConfig): ApiClientConfig {
  const normalizedBaseUrl = config.baseUrl.replace(/\/+$/, "");
  return config.tenantId
    ? { baseUrl: normalizedBaseUrl, tenantId: config.tenantId }
    : { baseUrl: normalizedBaseUrl };
}

export interface CredentialedRequestOptions {
  readonly method: "GET" | "HEAD" | "POST" | "PUT" | "PATCH" | "DELETE";
  readonly csrfToken?: string;
  readonly body?: unknown;
  readonly headers?: Readonly<Record<string, string>>;
}

/**
 * Builds browser fetch options for HttpOnly cookie authentication with in-memory CSRF synchronizer header attachment.
 */
export function createCredentialedRequestInit(options: CredentialedRequestOptions): RequestInit {
  const headers: Record<string, string> = {
    ...(options.headers ?? {}),
  };
  if (options.body !== undefined && headers["Content-Type"] === undefined) {
    headers["Content-Type"] = "application/json";
  }
  const isSafe = options.method === "GET" || options.method === "HEAD";
  if (!isSafe && options.csrfToken) {
    headers[CSRF_HEADER_NAME] = options.csrfToken;
  }
  return {
    method: options.method,
    credentials: "include",
    cache: "no-store",
    headers,
    ...(options.body !== undefined ? { body: JSON.stringify(options.body) } : {}),
  };
}
