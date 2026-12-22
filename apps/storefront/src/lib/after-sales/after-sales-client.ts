import {
  buildPresignedUploadRequest,
  createApiClientConfig,
  createCredentialedRequestInit,
  type CancellationResponse,
  type CreateCancellationRequest,
  type CreateExchangeRequest,
  type CreateReturnRequest,
  type CsrfTokenResponse,
  type ExchangeResponse,
  type InitiateReturnEvidenceRequest,
  type ReturnEvidenceDownloadResponse,
  type ReturnEvidenceUploadResponse,
  type ReturnResponse,
} from "@commerceos/api-client";
import { getPublicStorefrontEnv } from "../config/env.public";
import {
  createMalformedResponseError,
  isJsonMediaType,
  normalizeProblemDetails,
  normalizeTransportFailure,
} from "../api/errors";

export interface BrowserAfterSalesClientOptions {
  readonly basePath?: string;
  readonly timeoutMs?: number;
  readonly fetchImpl?: typeof fetch;
}

export interface BrowserAfterSalesClient {
  getCsrfToken(signal?: AbortSignal): Promise<CsrfTokenResponse>;
  listCancellations(
    orderId: string,
    signal?: AbortSignal,
  ): Promise<readonly CancellationResponse[]>;
  requestCancellation(
    orderId: string,
    payload: CreateCancellationRequest,
    idempotencyKey: string,
    csrfToken: string,
    signal?: AbortSignal,
  ): Promise<CancellationResponse>;
  listReturns(orderId: string, signal?: AbortSignal): Promise<readonly ReturnResponse[]>;
  createReturn(
    orderId: string,
    payload: CreateReturnRequest,
    idempotencyKey: string,
    csrfToken: string,
    signal?: AbortSignal,
  ): Promise<ReturnResponse>;
  withdrawReturn(
    returnRequestId: string,
    csrfToken: string,
    signal?: AbortSignal,
  ): Promise<ReturnResponse>;
  initiateEvidenceUpload(
    returnRequestId: string,
    payload: InitiateReturnEvidenceRequest,
    csrfToken: string,
    signal?: AbortSignal,
  ): Promise<ReturnEvidenceUploadResponse>;
  uploadEvidenceToPresignedUrl(
    authorization: ReturnEvidenceUploadResponse,
    file: File,
    signal?: AbortSignal,
  ): Promise<void>;
  completeEvidenceUpload(
    evidenceId: string,
    csrfToken: string,
    signal?: AbortSignal,
  ): Promise<void>;
  downloadEvidence(
    evidenceId: string,
    signal?: AbortSignal,
  ): Promise<ReturnEvidenceDownloadResponse>;
  createExchange(
    returnRequestId: string,
    payload: CreateExchangeRequest,
    idempotencyKey: string,
    csrfToken: string,
    signal?: AbortSignal,
  ): Promise<ExchangeResponse>;
  listExchanges(orderId: string, signal?: AbortSignal): Promise<readonly ExchangeResponse[]>;
}

const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

function normalizeUuid(raw: string, label: string): string {
  const clean = raw.trim().toLowerCase();
  if (!UUID_RE.test(clean)) {
    throw new Error(`Invalid ${label} identifier.`);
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
    throw new Error("Browser after-sales client only permits safe same-origin relative paths.");
  }
  return trimmed;
}

export function createBrowserAfterSalesClient(
  options: BrowserAfterSalesClientOptions = {},
): BrowserAfterSalesClient {
  const publicEnv = getPublicStorefrontEnv();
  const safeBasePath = normalizeSameOriginPath(options.basePath ?? publicEnv.apiBasePath);
  const config = createApiClientConfig({ baseUrl: safeBasePath });
  const timeoutMs = Math.min(Math.max(options.timeoutMs ?? 12_000, 250), 30_000);
  const fetchFn = options.fetchImpl ?? fetch;

  async function executeRequest<T>(
    relativePath: string,
    init: RequestInit,
    expectEmpty = false,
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
      if (expectEmpty && response.ok) {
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
        false,
        signal,
      );
    },
    listCancellations(orderId, signal) {
      return executeRequest<readonly CancellationResponse[]>(
        `/account/orders/${encodeURIComponent(normalizeUuid(orderId, "order"))}/cancellation-requests`,
        createCredentialedRequestInit({ method: "GET" }),
        false,
        signal,
      );
    },
    requestCancellation(orderId, payload, idempotencyKey, csrfToken, signal) {
      return executeRequest<CancellationResponse>(
        `/account/orders/${encodeURIComponent(normalizeUuid(orderId, "order"))}/cancellation-requests`,
        createCredentialedRequestInit({
          method: "POST",
          csrfToken,
          idempotencyKey,
          body: payload,
        }),
        false,
        signal,
      );
    },
    listReturns(orderId, signal) {
      return executeRequest<readonly ReturnResponse[]>(
        `/account/returns/orders/${encodeURIComponent(normalizeUuid(orderId, "order"))}`,
        createCredentialedRequestInit({ method: "GET" }),
        false,
        signal,
      );
    },
    createReturn(orderId, payload, idempotencyKey, csrfToken, signal) {
      return executeRequest<ReturnResponse>(
        `/account/returns/orders/${encodeURIComponent(normalizeUuid(orderId, "order"))}`,
        createCredentialedRequestInit({
          method: "POST",
          csrfToken,
          idempotencyKey,
          body: payload,
        }),
        false,
        signal,
      );
    },
    withdrawReturn(returnRequestId, csrfToken, signal) {
      return executeRequest<ReturnResponse>(
        `/account/returns/${encodeURIComponent(normalizeUuid(returnRequestId, "return request"))}/cancel`,
        createCredentialedRequestInit({ method: "POST", csrfToken }),
        false,
        signal,
      );
    },
    initiateEvidenceUpload(returnRequestId, payload, csrfToken, signal) {
      return executeRequest<ReturnEvidenceUploadResponse>(
        `/account/returns/${encodeURIComponent(normalizeUuid(returnRequestId, "return request"))}/evidence/uploads`,
        createCredentialedRequestInit({ method: "POST", csrfToken, body: payload }),
        false,
        signal,
      );
    },
    async uploadEvidenceToPresignedUrl(authorization, file, signal) {
      const built = buildPresignedUploadRequest(
        {
          method: authorization.method,
          url: authorization.url,
          formFields: authorization.formFields,
          requiredHeaders: authorization.requiredHeaders,
          maxBytes: authorization.maxBytes,
          expiresAt: authorization.expiresAt,
        },
        file,
        file.name,
      );
      const res = await fetchFn(built.url, { ...built.init, signal });
      if (!res.ok) {
        throw new Error(`Direct upload failed with status ${res.status}.`);
      }
    },
    completeEvidenceUpload(evidenceId, csrfToken, signal) {
      return executeRequest<void>(
        `/account/returns/evidence/${encodeURIComponent(normalizeUuid(evidenceId, "evidence"))}/complete`,
        createCredentialedRequestInit({ method: "POST", csrfToken }),
        true,
        signal,
      );
    },
    downloadEvidence(evidenceId, signal) {
      return executeRequest<ReturnEvidenceDownloadResponse>(
        `/account/returns/evidence/${encodeURIComponent(normalizeUuid(evidenceId, "evidence"))}/download`,
        createCredentialedRequestInit({ method: "GET" }),
        false,
        signal,
      );
    },
    createExchange(returnRequestId, payload, idempotencyKey, csrfToken, signal) {
      return executeRequest<ExchangeResponse>(
        `/account/returns/${encodeURIComponent(normalizeUuid(returnRequestId, "return request"))}/exchange`,
        createCredentialedRequestInit({
          method: "POST",
          csrfToken,
          idempotencyKey,
          body: payload,
        }),
        false,
        signal,
      );
    },
    listExchanges(orderId, signal) {
      return executeRequest<readonly ExchangeResponse[]>(
        `/account/returns/orders/${encodeURIComponent(normalizeUuid(orderId, "order"))}/exchanges`,
        createCredentialedRequestInit({ method: "GET" }),
        false,
        signal,
      );
    },
  };
}
