import { assertServerRuntime } from "../config/env.server";

assertServerRuntime("apps/storefront/src/lib/security/cookies");

export const SHOPPER_SESSION_COOKIE_NAMES = ["__Host-cos_shopper", "cos_shopper"] as const;
export const SHOPPER_PREAUTH_CSRF_COOKIE_NAMES = [
  "__Host-cos_shopper_csrf",
  "cos_shopper_csrf",
] as const;
export const GUEST_CART_COOKIE_NAMES = ["__Host-cos_guest_cart", "cos_guest_cart"] as const;
export const GUEST_ORDER_COOKIE_NAMES = ["__Host-cos_guest_order", "cos_guest_order"] as const;

export const APPROVED_SHOPPER_COOKIE_NAMES: ReadonlySet<string> = new Set([
  ...SHOPPER_SESSION_COOKIE_NAMES,
  ...SHOPPER_PREAUTH_CSRF_COOKIE_NAMES,
  ...GUEST_CART_COOKIE_NAMES,
  ...GUEST_ORDER_COOKIE_NAMES,
]);

export interface ParsedCookieEntry {
  readonly name: string;
  readonly value: string;
}

/**
 * Parses an incoming `Cookie` header and extracts ONLY approved shopper cookies.
 * Unrelated cookies (merchant, platform, analytics, or arbitrary cookies) are discarded.
 */
export function filterApprovedShopperCookies(
  rawCookieHeader: string | null | undefined,
): readonly ParsedCookieEntry[] {
  assertServerRuntime("filterApprovedShopperCookies");
  if (!rawCookieHeader || rawCookieHeader.trim().length === 0) {
    return [];
  }

  const seen = new Map<string, string>();
  const parts = rawCookieHeader.split(";");
  for (const part of parts) {
    const trimmed = part.trim();
    if (!trimmed) {
      continue;
    }
    const eqIdx = trimmed.indexOf("=");
    if (eqIdx <= 0) {
      continue;
    }
    const name = trimmed.slice(0, eqIdx).trim();
    const value = trimmed.slice(eqIdx + 1).trim();
    if (!APPROVED_SHOPPER_COOKIE_NAMES.has(name) || !value) {
      continue;
    }
    if (!seen.has(name)) {
      seen.set(name, value);
    }
  }

  return Array.from(seen.entries(), ([name, value]) => ({ name, value }));
}

export function buildApprovedShopperCookieHeader(
  rawCookieHeader: string | null | undefined,
): string | null {
  const entries = filterApprovedShopperCookies(rawCookieHeader);
  if (entries.length === 0) {
    return null;
  }
  return entries.map((e) => `${e.name}=${e.value}`).join("; ");
}

export function hasShopperSessionCookie(rawCookieHeader: string | null | undefined): boolean {
  const entries = filterApprovedShopperCookies(rawCookieHeader);
  return entries.some(
    (entry) => entry.name === "__Host-cos_shopper" || entry.name === "cos_shopper",
  );
}

export function hasGuestCartCookie(rawCookieHeader: string | null | undefined): boolean {
  const entries = filterApprovedShopperCookies(rawCookieHeader);
  return entries.some(
    (entry) => entry.name === "__Host-cos_guest_cart" || entry.name === "cos_guest_cart",
  );
}

export function hasAnyCartRelevantCookie(rawCookieHeader: string | null | undefined): boolean {
  return hasShopperSessionCookie(rawCookieHeader) || hasGuestCartCookie(rawCookieHeader);
}

export function hasGuestOrderCookie(rawCookieHeader: string | null | undefined): boolean {
  const entries = filterApprovedShopperCookies(rawCookieHeader);
  return entries.some(
    (entry) => entry.name === "__Host-cos_guest_order" || entry.name === "cos_guest_order",
  );
}

/**
 * Sanitizes an upstream `Set-Cookie` header for browser propagation:
 * - Allows only approved shopper session/CSRF cookies
 * - Strips any `Domain=` attribute to prevent cross-tenant parent-domain cookie leakage
 * - Enforces `Path=/`, `HttpOnly`, and `SameSite=Lax` (preserving `SameSite=Strict` if supplied)
 * - Enforces `Secure` on `__Host-` prefixed cookies
 */
export function sanitizeUpstreamSetCookie(
  rawSetCookie: string,
  options: { readonly forceSecure?: boolean } = {},
): string | null {
  assertServerRuntime("sanitizeUpstreamSetCookie");
  if (!rawSetCookie || rawSetCookie.trim().length === 0) {
    return null;
  }

  const segments = rawSetCookie
    .split(";")
    .map((s) => s.trim())
    .filter((s) => s.length > 0);
  if (segments.length === 0) {
    return null;
  }

  const nameValue = segments[0]!;
  const eqIdx = nameValue.indexOf("=");
  if (eqIdx <= 0) {
    return null;
  }
  const name = nameValue.slice(0, eqIdx).trim();
  const value = nameValue.slice(eqIdx + 1).trim();
  if (!APPROVED_SHOPPER_COOKIE_NAMES.has(name)) {
    return null;
  }
  if (/[\r\n]/.test(value)) {
    return null;
  }

  let hasSecure = Boolean(options.forceSecure) || name.startsWith("__Host-");
  let sameSite = "Lax";
  let maxAge: string | null = null;
  let expires: string | null = null;

  for (let i = 1; i < segments.length; i++) {
    const attr = segments[i]!;
    const attrEq = attr.indexOf("=");
    const attrName = (attrEq === -1 ? attr : attr.slice(0, attrEq)).trim().toLowerCase();
    const attrVal = attrEq === -1 ? "" : attr.slice(attrEq + 1).trim();

    if (attrName === "domain") {
      // Never propagate upstream Domain attributes across multi-tenant storefronts
      continue;
    }
    if (attrName === "secure") {
      hasSecure = true;
      continue;
    }
    if (attrName === "max-age" && /^-?[0-9]+$/.test(attrVal)) {
      maxAge = attrVal;
      continue;
    }
    if (attrName === "expires" && !/[\r\n;]/.test(attrVal) && attrVal.length > 0) {
      expires = attrVal;
      continue;
    }
    if (attrName === "samesite") {
      const normalized = attrVal.toLowerCase();
      if (normalized === "strict") {
        sameSite = "Strict";
      } else if (normalized === "lax") {
        sameSite = "Lax";
      }
      continue;
    }
  }

  const out: string[] = [`${name}=${value}`, "Path=/"];
  if (maxAge !== null) {
    out.push(`Max-Age=${maxAge}`);
  }
  if (expires !== null) {
    out.push(`Expires=${expires}`);
  }
  out.push("HttpOnly");
  if (hasSecure) {
    out.push("Secure");
  }
  out.push(`SameSite=${sameSite}`);

  return out.join("; ");
}

export function extractSanitizedSetCookies(
  upstreamHeaders: Headers,
  options: { readonly forceSecure?: boolean } = {},
): readonly string[] {
  const rawList =
    typeof upstreamHeaders.getSetCookie === "function"
      ? upstreamHeaders.getSetCookie()
      : upstreamHeaders.get("set-cookie")
        ? [upstreamHeaders.get("set-cookie")!]
        : [];

  const sanitized: string[] = [];
  for (const raw of rawList) {
    const clean = sanitizeUpstreamSetCookie(raw, options);
    if (clean) {
      sanitized.push(clean);
    }
  }
  return sanitized;
}

export function buildClearShopperSessionSetCookies(secure: boolean): readonly string[] {
  const names = secure
    ? ["__Host-cos_shopper", "__Host-cos_shopper_csrf"]
    : ["cos_shopper", "cos_shopper_csrf"];
  return names.map((name) => {
    const parts = [`${name}=`, "Path=/", "Max-Age=0", "HttpOnly"];
    if (secure || name.startsWith("__Host-")) {
      parts.push("Secure");
    }
    parts.push("SameSite=Lax");
    return parts.join("; ");
  });
}

export function buildClearGuestCartSetCookie(secure: boolean): string {
  const name = secure ? "__Host-cos_guest_cart" : "cos_guest_cart";
  const parts = [`${name}=`, "Path=/", "Max-Age=0", "HttpOnly"];
  if (secure || name.startsWith("__Host-")) {
    parts.push("Secure");
  }
  parts.push("SameSite=Lax");
  return parts.join("; ");
}
