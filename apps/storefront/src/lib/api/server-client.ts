import { createApiClientConfig } from "@commerceos/api-client";
import { assertServerRuntime, loadServerStorefrontEnv } from "../config/env.server";
import {
  createMalformedResponseError,
  isJsonMediaType,
  normalizeProblemDetails,
  normalizeTransportFailure,
  StorefrontApiError,
} from "./errors";

assertServerRuntime("apps/storefront/src/lib/api/server-client");

export type ServerHttpMethod = "GET" | "HEAD" | "POST" | "PUT" | "PATCH" | "DELETE";

export interface ServerRequestContext {
  readonly backendOrigin?: string;
  readonly timeoutMs?: number;
  readonly requestId?: string;
  readonly headers?: Readonly<Record<string, string>>;
  readonly fetchImpl?: typeof fetch;
}

export interface ServerRequestOptions {
  readonly method?: ServerHttpMethod;
  readonly headers?: Readonly<Record<string, string>>;
  readonly trustedInternalHeaders?: Readonly<Record<string, string>>;
  readonly trustedShopperCookie?: string | null;
  readonly trustedOrigin?: string | null;
  readonly trustedForwardedProto?: "http" | "https" | null;
  readonly trustedCsrfToken?: string | null;
  readonly body?: string | Uint8Array;
}

export interface ServerBackendResponse<T = unknown> {
  readonly status: number;
  readonly headers: Headers;
  readonly data: T;
}

export interface ServerBackendClient {
  readonly backendOrigin: string;
  readonly requestId?: string;
  requestJson<T>(path: string, options?: ServerRequestOptions): Promise<ServerBackendResponse<T>>;
  checkHealth(): Promise<{ readonly ok: boolean; readonly status: number }>;
}

const RESERVED_SPOOFABLE_HEADERS = new Set([
  "host",
  "connection",
  "content-length",
  "transfer-encoding",
  "x-tenant-id",
  "x-forwarded-host",
  "x-forwarded-proto",
  "x-internal-tenant-host",
  "x-internal-tenant-timestamp",
  "x-internal-tenant-signature",
  "x-csrf-token",
  "origin",
  "authorization",
  "cookie",
]);

const TRUSTED_INTERNAL_HEADER_NAMES = new Set([
  "x-internal-tenant-host",
  "x-internal-tenant-timestamp",
  "x-internal-tenant-signature",
]);

function validateBackendOrigin(rawOrigin: string): string {
  const parsed = new URL(rawOrigin);
  if (parsed.protocol !== "http:" && parsed.protocol !== "https:") {
    throw new Error("Invalid backend origin protocol.");
  }
  if (parsed.username || parsed.password || parsed.search || parsed.hash) {
    throw new Error("Backend origin must not include credentials, query, or hash.");
  }
  return parsed.origin;
}

function validateRelativeBackendPath(rawPath: string, expectedOrigin: string): URL {
  const trimmed = rawPath.trim();
  if (
    !trimmed.startsWith("/") ||
    trimmed.startsWith("//") ||
    trimmed.includes("://") ||
    trimmed.includes("\\") ||
    trimmed.includes("#")
  ) {
    throw new Error("Backend request path must be a safe relative path.");
  }

  let decoded: string;
  try {
    decoded = decodeURIComponent(trimmed);
  } catch {
    throw new Error("Backend request path contains invalid percent encoding.");
  }
  if (decoded.includes("..") || decoded.includes("\\")) {
    throw new Error("Backend request path traversal is forbidden.");
  }

  const resolved = new URL(trimmed, expectedOrigin);
  if (resolved.origin !== expectedOrigin) {
    throw new Error("Resolved backend URL origin mismatch.");
  }
  return resolved;
}

function copySafeHeaders(
  target: Headers,
  source: Readonly<Record<string, string>> | undefined,
): void {
  if (!source) {
    return;
  }
  for (const [rawKey, rawValue] of Object.entries(source)) {
    const lower = rawKey.trim().toLowerCase();
    if (!lower || RESERVED_SPOOFABLE_HEADERS.has(lower)) {
      continue;
    }
    target.set(rawKey, rawValue);
  }
}

function copyTrustedInternalHeaders(
  target: Headers,
  source: Readonly<Record<string, string>> | undefined,
): void {
  if (!source) {
    return;
  }
  for (const [rawKey, rawValue] of Object.entries(source)) {
    const lower = rawKey.trim().toLowerCase();
    if (TRUSTED_INTERNAL_HEADER_NAMES.has(lower)) {
      target.set(rawKey, rawValue);
    }
  }
}

/**
 * Creates a strictly request-scoped server backend transport client.
 * Zero global mutable tenant state or shared mutable headers exist across callers.
 */
export function createServerBackendClient(context: ServerRequestContext = {}): ServerBackendClient {
  assertServerRuntime("createServerBackendClient");

  const env = context.backendOrigin ? null : loadServerStorefrontEnv();
  const origin = validateBackendOrigin(
    createApiClientConfig({
      baseUrl: context.backendOrigin ?? env!.backendOrigin,
    }).baseUrl,
  );
  const timeoutMs = Math.min(
    Math.max(context.timeoutMs ?? env?.requestTimeoutMs ?? 5000, 100),
    30_000,
  );
  const fetchFn = context.fetchImpl ?? fetch;
  const baseHeadersSnapshot = context.headers ? { ...context.headers } : undefined;
  const requestId = context.requestId;

  async function requestJson<T>(
    path: string,
    options: ServerRequestOptions = {},
  ): Promise<ServerBackendResponse<T>> {
    const method: ServerHttpMethod = options.method ?? "GET";
    const targetUrl = validateRelativeBackendPath(path, origin);

    const headers = new Headers();
    headers.set("accept", "application/json");
    copySafeHeaders(headers, baseHeadersSnapshot);
    copySafeHeaders(headers, options.headers);
    copyTrustedInternalHeaders(headers, options.trustedInternalHeaders);
    if (options.trustedShopperCookie) {
      headers.set("cookie", options.trustedShopperCookie);
    }
    if (options.trustedOrigin) {
      headers.set("origin", options.trustedOrigin);
    }
    if (options.trustedForwardedProto) {
      headers.set("x-forwarded-proto", options.trustedForwardedProto);
    }
    if (options.trustedCsrfToken) {
      headers.set("x-csrf-token", options.trustedCsrfToken);
    }
    if (requestId) {
      headers.set("x-request-id", requestId);
    }

    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), timeoutMs);

    try {
      const response = await fetchFn(targetUrl.toString(), {
        method,
        headers,
        body: options.body as BodyInit | undefined,
        cache: "no-store",
        redirect: "manual",
        signal: controller.signal,
      });

      if (response.status >= 300 && response.status < 400) {
        throw createMalformedResponseError();
      }

      if (response.status === 204) {
        return {
          status: 204,
          headers: response.headers,
          data: undefined as T,
        };
      }

      const contentType = response.headers.get("content-type");
      let parsedBody: unknown = null;
      if (isJsonMediaType(contentType)) {
        const text = await response.text();
        if (text.length > 0) {
          try {
            parsedBody = JSON.parse(text) as unknown;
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
        throw normalizeProblemDetails(response.status, parsedBody, response.headers);
      }

      return {
        status: response.status,
        headers: response.headers,
        data: parsedBody as T,
      };
    } catch (error) {
      throw normalizeTransportFailure(error);
    } finally {
      clearTimeout(timer);
    }
  }

  return {
    backendOrigin: origin,
    requestId,
    requestJson,
    async checkHealth(): Promise<{ readonly ok: boolean; readonly status: number }> {
      try {
        const res = await requestJson<unknown>("/actuator/health", { method: "GET" });
        return { ok: res.status >= 200 && res.status < 300, status: res.status };
      } catch (error) {
        if (error instanceof StorefrontApiError) {
          return { ok: false, status: error.status };
        }
        return { ok: false, status: 503 };
      }
    },
  };
}
