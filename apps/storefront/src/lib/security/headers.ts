import { assertServerRuntime } from "../config/env.server";

assertServerRuntime("apps/storefront/src/lib/security/headers");

const SPOOFABLE_OR_HOP_HEADERS = new Set([
  "host",
  "connection",
  "keep-alive",
  "proxy-authenticate",
  "proxy-authorization",
  "te",
  "trailer",
  "transfer-encoding",
  "upgrade",
  "content-length",
  "cookie",
  "authorization",
  "x-csrf-token",
  "x-tenant-id",
  "x-forwarded-host",
  "x-forwarded-for",
  "x-forwarded-proto",
  "x-forwarded-port",
  "x-real-ip",
  "forwarded",
  "x-internal-tenant-host",
  "x-internal-tenant-timestamp",
  "x-internal-tenant-signature",
]);

const SAFE_FORWARDED_READ_HEADERS = new Set(["accept", "accept-language", "x-request-id"]);

export function hasClientTenantOverrideHeader(headers: Headers): boolean {
  for (const [key] of headers.entries()) {
    if (key.toLowerCase() === "x-tenant-id") {
      return true;
    }
  }
  return false;
}

/**
 * Strips all browser-supplied internal trust, tenant override, forwarded, and auth headers
 * and retains only a strict allowlist of safe read metadata.
 */
export function stripSpoofedInternalHeaders(incoming: Headers): Headers {
  assertServerRuntime("stripSpoofedInternalHeaders");
  const sanitized = new Headers();

  for (const [rawName, rawValue] of incoming.entries()) {
    const lower = rawName.trim().toLowerCase();
    if (!lower || SPOOFABLE_OR_HOP_HEADERS.has(lower)) {
      continue;
    }
    if (!SAFE_FORWARDED_READ_HEADERS.has(lower)) {
      continue;
    }
    const cleaned = rawValue.replace(/[\r\n]/g, "").trim();
    if (cleaned.length > 0 && cleaned.length <= 256) {
      sanitized.set(lower, cleaned);
    }
  }

  return sanitized;
}

export function isSpoofableInternalHeaderName(headerName: string): boolean {
  return SPOOFABLE_OR_HOP_HEADERS.has(headerName.trim().toLowerCase());
}
