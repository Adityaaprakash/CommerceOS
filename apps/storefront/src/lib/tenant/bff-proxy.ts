import crypto from "node:crypto";
import {
  assertServerRuntime,
  loadServerStorefrontEnv,
  type ServerStorefrontEnv,
} from "../config/env.server";
import { stripSpoofedInternalHeaders } from "../security/headers";
import { signInternalTenantHost } from "../security/hmac";
import { resolveIncomingStorefrontHost } from "./host-resolution";
import { validatePublicBffRoute } from "./proxy-policy";

assertServerRuntime("apps/storefront/src/lib/tenant/bff-proxy");

export interface BffProxyDependencies {
  readonly env?: ServerStorefrontEnv;
  readonly fetchImpl?: typeof fetch;
  readonly nowMs?: number;
}

const ALLOWED_MEDIA_CONTENT_TYPES = new Set(["image/jpeg", "image/png"]);

function baseNoStoreHeaders(): Headers {
  const headers = new Headers();
  headers.set("Cache-Control", "no-store, private, max-age=0");
  headers.set("Pragma", "no-cache");
  headers.set("Vary", "Host");
  headers.set("X-Content-Type-Options", "nosniff");
  return headers;
}

function jsonErrorResponse(status: number, code: string, detail: string): Response {
  const headers = baseNoStoreHeaders();
  headers.set("Content-Type", "application/json");
  return new Response(
    JSON.stringify({
      status,
      code,
      detail,
    }),
    { status, headers },
  );
}

/**
 * Handles a browser-facing BFF request by validating the route allowlist, resolving the trusted
 * storefront hostname, stripping spoofed headers, signing `X-Internal-Tenant-Host`, and
 * forwarding safely with `cache: "no-store"` and `redirect: "manual"`.
 */
export async function handleStorefrontBffRequest(
  request: Request,
  pathSegments: readonly string[],
  deps: BffProxyDependencies = {},
): Promise<Response> {
  assertServerRuntime("handleStorefrontBffRequest");

  const env = deps.env ?? loadServerStorefrontEnv();
  const reqUrl = new URL(request.url);
  const routeCheck = validatePublicBffRoute(
    request.method,
    pathSegments,
    reqUrl.searchParams,
    env.backendOrigin,
  );
  if (!routeCheck.ok) {
    return jsonErrorResponse(routeCheck.status, routeCheck.code, routeCheck.detail);
  }

  const hostResolution = resolveIncomingStorefrontHost({
    headers: request.headers,
    trustForwardedHost: env.trustForwardedHost,
    trustedProxyHosts: env.trustedProxyHosts,
    baseDomain: env.baseDomain,
  });
  if (!hostResolution.ok) {
    if (hostResolution.reason === "TENANT_OVERRIDE_REJECTED") {
      return jsonErrorResponse(
        403,
        "TENANT_OVERRIDE_REJECTED",
        "Client tenant overrides are forbidden on storefronts.",
      );
    }
    return jsonErrorResponse(404, "STOREFRONT_UNAVAILABLE", "Storefront is unavailable.");
  }

  if (!env.internalHmacSecret) {
    return jsonErrorResponse(
      503,
      "STOREFRONT_CONFIGURATION_UNAVAILABLE",
      "Storefront service configuration is incomplete.",
    );
  }

  const signed = signInternalTenantHost({
    base64Secret: env.internalHmacSecret,
    method: routeCheck.method,
    requestUriPath: routeCheck.backendPath,
    host: hostResolution.host,
    nowMs: deps.nowMs,
  });

  const outboundHeaders = stripSpoofedInternalHeaders(request.headers);
  if (!outboundHeaders.has("x-request-id")) {
    outboundHeaders.set("x-request-id", crypto.randomUUID());
  }
  for (const [key, value] of Object.entries(signed.headers)) {
    outboundHeaders.set(key, value);
  }

  const fetchFn = deps.fetchImpl ?? fetch;
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), env.requestTimeoutMs);

  try {
    const upstream = await fetchFn(routeCheck.targetUrl, {
      method: routeCheck.method,
      headers: outboundHeaders,
      cache: "no-store",
      redirect: "manual",
      signal: controller.signal,
    });

    if (upstream.status >= 300 && upstream.status < 400) {
      return jsonErrorResponse(
        502,
        "UPSTREAM_REDIRECT_REJECTED",
        "Upstream storefront response is invalid.",
      );
    }

    if (upstream.status === 403 || upstream.status === 404 || upstream.status === 422) {
      return jsonErrorResponse(
        404,
        "STOREFRONT_UNAVAILABLE",
        "Requested storefront resource is unavailable.",
      );
    }

    if (upstream.status >= 500) {
      return jsonErrorResponse(
        502,
        "UPSTREAM_ERROR",
        "Storefront service is temporarily unavailable.",
      );
    }

    if (!upstream.ok) {
      return jsonErrorResponse(
        upstream.status,
        "STOREFRONT_REQUEST_FAILED",
        "Unable to fulfill storefront request.",
      );
    }

    const resHeaders = baseNoStoreHeaders();
    if (routeCheck.responseMode === "media") {
      const upstreamType = (upstream.headers.get("content-type") ?? "")
        .split(";")[0]!
        .trim()
        .toLowerCase();
      if (!ALLOWED_MEDIA_CONTENT_TYPES.has(upstreamType)) {
        return jsonErrorResponse(
          502,
          "UNSAFE_MEDIA_CONTENT_TYPE",
          "Unsupported media content type.",
        );
      }
      resHeaders.set("Content-Type", upstreamType);
      resHeaders.set("Content-Security-Policy", "default-src 'none'");
      const bodyBytes = await upstream.arrayBuffer();
      return new Response(bodyBytes, { status: 200, headers: resHeaders });
    }

    const upstreamType = (upstream.headers.get("content-type") ?? "").toLowerCase();
    if (!upstreamType.includes("application/json")) {
      return jsonErrorResponse(
        502,
        "UNEXPECTED_UPSTREAM_RESPONSE",
        "Unexpected upstream response format.",
      );
    }

    const text = await upstream.text();
    resHeaders.set("Content-Type", "application/json");
    return new Response(text, { status: 200, headers: resHeaders });
  } catch (error) {
    if (error instanceof DOMException && error.name === "AbortError") {
      return jsonErrorResponse(504, "UPSTREAM_TIMEOUT", "Storefront service timed out.");
    }
    return jsonErrorResponse(
      502,
      "UPSTREAM_UNAVAILABLE",
      "Storefront service is temporarily unavailable.",
    );
  } finally {
    clearTimeout(timer);
  }
}
