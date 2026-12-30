import crypto from "node:crypto";
import type {
  PublicCollectionSummary,
  PublicProductCard,
  StorefrontConfigResponse,
  StorefrontPageResponse,
} from "@commerceos/api-client";
import { StorefrontApiError } from "../api/errors";
import { createServerBackendClient } from "../api/server-client";
import {
  assertServerRuntime,
  loadServerStorefrontEnv,
  type ServerStorefrontEnv,
} from "../config/env.server";
import { signInternalTenantHost } from "../security/hmac";
import { isHttpsRequest } from "../security/csp";
import { resolveIncomingStorefrontHost } from "../tenant/host-resolution";

assertServerRuntime("apps/storefront/src/lib/preview/preview-session");

export const PREVIEW_COOKIE_HTTP = "cos_preview";
export const PREVIEW_COOKIE_HTTPS = "__Host-cos_preview";
export const PREVIEW_RESOLVE_PATH = "/api/v1/storefront-preview/resolve";

export interface StorefrontPreviewSnapshot {
  readonly previewId: string;
  readonly tenantId: string;
  readonly host: string;
  readonly storefrontPublished: boolean;
  readonly target: "THEME" | "PAGE";
  readonly themeRevisionId: string;
  readonly themeVersion: number;
  readonly themeRevision: number;
  readonly themeKind: "DRAFT" | "PUBLISHED";
  readonly pageSlug?: string | null;
  readonly pageId?: string | null;
  readonly pageKind?: "DRAFT" | "PUBLISHED" | null;
  readonly expiresAt: string;
  readonly replayPolicy: string;
  readonly config: StorefrontConfigResponse;
  readonly homePage?: StorefrontPageResponse | null;
  readonly targetPage?: StorefrontPageResponse | null;
  readonly featuredCollections?: readonly PublicCollectionSummary[];
  readonly featuredProducts?: readonly PublicProductCard[];
}

export type PreviewResolveResult =
  | { readonly ok: true; readonly snapshot: StorefrontPreviewSnapshot; readonly host: string }
  | {
      readonly ok: false;
      readonly reason:
        | "MISSING_TOKEN"
        | "INVALID_OR_EXPIRED"
        | "SUPERSEDED"
        | "FORBIDDEN"
        | "UNAVAILABLE"
        | "UPSTREAM_ERROR";
      readonly message: string;
      readonly status: number;
    };

export function previewCookieName(headers: Headers, protocol?: string): string {
  return isHttpsRequest(headers, protocol) ? PREVIEW_COOKIE_HTTPS : PREVIEW_COOKIE_HTTP;
}

export function extractPreviewTokenFromCookies(headers: Headers): string | null {
  const cookieHeader = headers.get("cookie");
  if (!cookieHeader) {
    return null;
  }
  const entries = cookieHeader.split(";");
  for (const name of [PREVIEW_COOKIE_HTTPS, PREVIEW_COOKIE_HTTP]) {
    for (const raw of entries) {
      const idx = raw.indexOf("=");
      if (idx <= 0) continue;
      const key = raw.slice(0, idx).trim();
      if (key === name) {
        const value = raw.slice(idx + 1).trim();
        if (value.length > 0 && value.length <= 2048) {
          return value;
        }
      }
    }
  }
  return null;
}

export function isValidPreviewTokenShape(raw: string | null | undefined): raw is string {
  if (!raw) return false;
  const trimmed = raw.trim();
  return trimmed.length >= 20 && trimmed.length <= 2048 && /^[A-Za-z0-9_.-]+$/.test(trimmed);
}

/**
 * Resolves a verified private draft preview snapshot from the backend using HMAC-signed
 * `X-Internal-Tenant-Host` and `X-Preview-Token` header (never query params).
 */
export async function resolveStorefrontPreview(options: {
  readonly headers: Headers;
  readonly token: string | null;
  readonly env?: ServerStorefrontEnv;
  readonly fetchImpl?: typeof fetch;
}): Promise<PreviewResolveResult> {
  assertServerRuntime("resolveStorefrontPreview");
  if (!isValidPreviewTokenShape(options.token)) {
    return {
      ok: false,
      reason: "MISSING_TOKEN",
      status: 401,
      message:
        "No valid draft preview token is active. Open a fresh preview from your merchant dashboard.",
    };
  }

  const env = options.env ?? loadServerStorefrontEnv();
  const hostResolution = resolveIncomingStorefrontHost({
    headers: options.headers,
    trustForwardedHost: env.trustForwardedHost,
    trustedProxyHosts: env.trustedProxyHosts,
    baseDomain: env.baseDomain,
  });
  if (!hostResolution.ok) {
    return {
      ok: false,
      reason: "UNAVAILABLE",
      status: 403,
      message: "Preview storefront host could not be verified.",
    };
  }
  if (!env.internalHmacSecret) {
    return {
      ok: false,
      reason: "UPSTREAM_ERROR",
      status: 503,
      message: "Storefront preview signing configuration is unavailable.",
    };
  }

  const signed = signInternalTenantHost({
    base64Secret: env.internalHmacSecret,
    method: "POST",
    requestUriPath: PREVIEW_RESOLVE_PATH,
    host: hostResolution.host,
  });

  const client = createServerBackendClient({
    backendOrigin: env.backendOrigin,
    timeoutMs: env.requestTimeoutMs,
    requestId: crypto.randomUUID(),
    fetchImpl: options.fetchImpl,
  });

  try {
    const response = await client.requestJson<StorefrontPreviewSnapshot>(PREVIEW_RESOLVE_PATH, {
      method: "POST",
      headers: {
        "X-Preview-Token": options.token.trim(),
      },
      trustedInternalHeaders: signed.headers,
    });
    if (!response.data || !response.data.config?.theme?.settings) {
      return {
        ok: false,
        reason: "UPSTREAM_ERROR",
        status: 502,
        message: "Preview response payload was incomplete.",
      };
    }
    return { ok: true, snapshot: response.data, host: hostResolution.host };
  } catch (error) {
    if (error instanceof StorefrontApiError) {
      if (error.status === 409) {
        return {
          ok: false,
          reason: "SUPERSEDED",
          status: 409,
          message:
            "This draft changed or was published after the preview link was created. Generate a new preview from the merchant dashboard.",
        };
      }
      if (error.status === 403) {
        return {
          ok: false,
          reason: "FORBIDDEN",
          status: 403,
          message: "This preview link is not authorized for this storefront host or workspace.",
        };
      }
      if (error.status === 401) {
        return {
          ok: false,
          reason: "INVALID_OR_EXPIRED",
          status: 401,
          message:
            "This preview link is invalid or has expired. Generate a fresh preview from your merchant dashboard.",
        };
      }
      return {
        ok: false,
        reason: "UPSTREAM_ERROR",
        status: error.status,
        message: "Preview service could not load the requested draft snapshot.",
      };
    }
    return {
      ok: false,
      reason: "UPSTREAM_ERROR",
      status: 502,
      message: "Preview service encountered an unexpected error.",
    };
  }
}

export function applyPreviewSecurityHeaders(headers: Headers): void {
  headers.set("Cache-Control", "private, no-store, max-age=0");
  headers.set("Pragma", "no-cache");
  headers.set("X-Robots-Tag", "noindex, nofollow");
  headers.set("Referrer-Policy", "no-referrer");
  headers.set("X-Content-Type-Options", "nosniff");
  headers.set("Vary", "Host, Cookie");
}
