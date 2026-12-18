import crypto from "node:crypto";
import type { StorefrontConfigResponse } from "@commerceos/api-client";
import { StorefrontApiError } from "../api/errors";
import { createServerBackendClient } from "../api/server-client";
import {
  assertServerRuntime,
  loadServerStorefrontEnv,
  type ServerStorefrontEnv,
} from "../config/env.server";
import { signInternalTenantHost } from "../security/hmac";
import { resolveIncomingStorefrontHost, type HostResolutionFailureReason } from "./host-resolution";

assertServerRuntime("apps/storefront/src/lib/tenant/bootstrap");

export type StorefrontBootstrapResult =
  | {
      readonly status: "PUBLISHED";
      readonly host: string;
      readonly port: number | null;
      readonly config: StorefrontConfigResponse;
    }
  | {
      readonly status: "UNAVAILABLE";
      readonly reason: HostResolutionFailureReason | "UNKNOWN_OR_UNPUBLISHED";
    }
  | {
      readonly status: "UPSTREAM_ERROR";
      readonly httpStatus: number;
    };

export interface ResolveBootstrapOptions {
  readonly headers: Headers;
  readonly env?: ServerStorefrontEnv;
  readonly fetchImpl?: typeof fetch;
  readonly nowMs?: number;
  readonly requestId?: string;
}

const CONFIG_PATH = "/api/v1/storefront/config";

function isValidConfigPayload(data: unknown): data is StorefrontConfigResponse {
  if (!data || typeof data !== "object") {
    return false;
  }
  const candidate = data as Partial<StorefrontConfigResponse>;
  return Boolean(
    candidate.merchant &&
    typeof candidate.merchant.displayName === "string" &&
    candidate.theme &&
    candidate.theme.settings,
  );
}

/**
 * Resolves the authoritative published storefront configuration for an SSR request using
 * HMAC-signed `X-Internal-Tenant-Host` and strict `cache: "no-store"` semantics.
 */
export async function resolveStorefrontBootstrap(
  options: ResolveBootstrapOptions,
): Promise<StorefrontBootstrapResult> {
  assertServerRuntime("resolveStorefrontBootstrap");

  const env = options.env ?? loadServerStorefrontEnv();
  const hostResolution = resolveIncomingStorefrontHost({
    headers: options.headers,
    trustForwardedHost: env.trustForwardedHost,
    trustedProxyHosts: env.trustedProxyHosts,
    baseDomain: env.baseDomain,
  });

  if (!hostResolution.ok) {
    return { status: "UNAVAILABLE", reason: hostResolution.reason };
  }

  if (!env.internalHmacSecret) {
    return { status: "UPSTREAM_ERROR", httpStatus: 503 };
  }

  const signed = signInternalTenantHost({
    base64Secret: env.internalHmacSecret,
    method: "GET",
    requestUriPath: CONFIG_PATH,
    host: hostResolution.host,
    nowMs: options.nowMs,
  });

  const client = createServerBackendClient({
    backendOrigin: env.backendOrigin,
    timeoutMs: env.requestTimeoutMs,
    requestId: options.requestId ?? crypto.randomUUID(),
    fetchImpl: options.fetchImpl,
  });

  try {
    const response = await client.requestJson<StorefrontConfigResponse>(CONFIG_PATH, {
      method: "GET",
      trustedInternalHeaders: signed.headers,
    });
    if (!isValidConfigPayload(response.data)) {
      return { status: "UPSTREAM_ERROR", httpStatus: 502 };
    }
    return {
      status: "PUBLISHED",
      host: hostResolution.host,
      port: hostResolution.port,
      config: response.data,
    };
  } catch (error) {
    if (error instanceof StorefrontApiError) {
      if (
        error.status === 403 ||
        error.status === 404 ||
        error.status === 422 ||
        error.code === "TENANCY_NOT_RESOLVED" ||
        error.code === "NOT_FOUND"
      ) {
        return { status: "UNAVAILABLE", reason: "UNKNOWN_OR_UNPUBLISHED" };
      }
      return { status: "UPSTREAM_ERROR", httpStatus: error.status };
    }
    return { status: "UPSTREAM_ERROR", httpStatus: 502 };
  }
}
