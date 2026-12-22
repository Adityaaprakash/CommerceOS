import {
  createApiClientConfig,
  createCredentialedRequestInit,
  type CsrfTokenResponse,
  type PersonalDataExportResponse,
  type PrivacyRequestPageResponse,
  type PrivacyRequestResponse,
  type SubmitPrivacyRequest,
} from "@commerceos/api-client";
import { getPublicStorefrontEnv } from "../config/env.public";
import {
  createMalformedResponseError,
  isJsonMediaType,
  normalizeProblemDetails,
  normalizeTransportFailure,
} from "../api/errors";

export interface BrowserPrivacyClientOptions {
  readonly basePath?: string;
  readonly timeoutMs?: number;
  readonly fetchImpl?: typeof fetch;
}

export interface BrowserPrivacyClient {
  getCsrfToken(signal?: AbortSignal): Promise<CsrfTokenResponse>;
  listPrivacyRequests(
    cursor?: string | null,
    limit?: number,
    signal?: AbortSignal,
  ): Promise<PrivacyRequestPageResponse>;
  submitPrivacyRequest(
    payload: SubmitPrivacyRequest,
    csrfToken: string,
    signal?: AbortSignal,
  ): Promise<PrivacyRequestResponse>;
  getPrivacyRequest(requestId: string, signal?: AbortSignal): Promise<PrivacyRequestResponse>;
  exportPersonalData(requestId: string, signal?: AbortSignal): Promise<PersonalDataExportResponse>;
}

const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

function normalizeUuid(raw: string): string {
  const clean = raw.trim().toLowerCase();
  if (!UUID_RE.test(clean)) {
    throw new Error("Invalid privacy request identifier.");
  }
  return clean;
}

function normalizeSameOriginPath(path: string): string {
  const trimmed = path.trim();
  if (
    !trimmed.startsWith("/") ||
    trimmed.startsWith("//") ||
    trimmed.includes("://") ||
    trimmed.includes("\\")
  ) {
    throw new Error("Browser privacy client only permits safe same-origin relative paths.");
  }
  return trimmed;
}

export function createBrowserPrivacyClient(
  options: BrowserPrivacyClientOptions = {},
): BrowserPrivacyClient {
  const publicEnv = getPublicStorefrontEnv();
  const safeBasePath = normalizeSameOriginPath(options.basePath ?? publicEnv.apiBasePath);
  const config = createApiClientConfig({ baseUrl: safeBasePath });
  const timeoutMs = Math.min(Math.max(options.timeoutMs ?? 12_000, 250), 30_000);
  const fetchFn = options.fetchImpl ?? fetch;

  async function executeRequest<T>(
    relativePath: string,
    init: RequestInit,
    externalSignal?: AbortSignal,
  ): Promise<T> {
    const url = `${config.baseUrl}${normalizeSameOriginPath(relativePath)}`;
    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), timeoutMs);
    const onAbort = () => controller.abort();
    if (externalSignal) {
      if (externalSignal.aborted) {
        clearTimeout(timer);
        controller.abort();
      } else {
        externalSignal.addEventListener("abort", onAbort, { once: true });
      }
    }
    try {
      const response = await fetchFn(url, { ...init, signal: controller.signal });
      const contentType = response.headers.get("content-type");
      let payload: unknown = null;
      if (isJsonMediaType(contentType)) {
        const text = await response.text();
        if (text.length > 0) {
          try {
            payload = JSON.parse(text) as unknown;
          } catch {
            if (response.ok) throw createMalformedResponseError();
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
      externalSignal?.removeEventListener("abort", onAbort);
    }
  }

  return {
    getCsrfToken(signal) {
      return executeRequest<CsrfTokenResponse>(
        "/auth/csrf",
        createCredentialedRequestInit({ method: "GET" }),
        signal,
      );
    },
    listPrivacyRequests(cursor, limit = 20, signal) {
      const qs = new URLSearchParams();
      if (cursor) qs.set("cursor", cursor);
      if (limit) qs.set("limit", String(limit));
      const suffix = qs.toString() ? `?${qs.toString()}` : "";
      return executeRequest<PrivacyRequestPageResponse>(
        `/account/privacy-requests${suffix}`,
        createCredentialedRequestInit({ method: "GET" }),
        signal,
      );
    },
    submitPrivacyRequest(payload, csrfToken, signal) {
      return executeRequest<PrivacyRequestResponse>(
        "/account/privacy-requests",
        createCredentialedRequestInit({ method: "POST", csrfToken, body: payload }),
        signal,
      );
    },
    getPrivacyRequest(requestId, signal) {
      return executeRequest<PrivacyRequestResponse>(
        `/account/privacy-requests/${encodeURIComponent(normalizeUuid(requestId))}`,
        createCredentialedRequestInit({ method: "GET" }),
        signal,
      );
    },
    exportPersonalData(requestId, signal) {
      return executeRequest<PersonalDataExportResponse>(
        `/account/privacy-requests/${encodeURIComponent(normalizeUuid(requestId))}/export`,
        createCredentialedRequestInit({ method: "GET" }),
        signal,
      );
    },
  };
}
