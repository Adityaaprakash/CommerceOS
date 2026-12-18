import { assertServerRuntime } from "../config/env.server";

assertServerRuntime("apps/storefront/src/lib/security/csrf");

export const CSRF_HEADER_NAME = "X-CSRF-Token" as const;

export type OriginCheckResult =
  | { readonly ok: true; readonly origin: string }
  | { readonly ok: false; readonly code: "ORIGIN_REJECTED"; readonly detail: string };

export function resolveRequestScheme(
  requestUrl: string,
  headers: Headers,
  trustForwardedProto: boolean,
): "http" | "https" {
  if (trustForwardedProto) {
    const proto = headers.get("x-forwarded-proto")?.trim().toLowerCase();
    if (proto === "https") {
      return "https";
    }
    if (proto === "http") {
      return "http";
    }
  }
  try {
    const parsed = new URL(requestUrl);
    return parsed.protocol === "https:" ? "https" : "http";
  } catch {
    return "http";
  }
}

export function buildExpectedStorefrontOrigin(
  scheme: "http" | "https",
  host: string,
  port: number | null,
): string {
  if (port === null || (scheme === "https" && port === 443) || (scheme === "http" && port === 80)) {
    return `${scheme}://${host}`;
  }
  return `${scheme}://${host}:${port}`;
}

/**
 * Validates that a browser mutation supplies an explicit `Origin` matching the resolved
 * storefront origin (with strict same-origin `Referer` check when applicable).
 */
export function validateStorefrontMutationOrigin(
  headers: Headers,
  expectedOrigin: string,
): OriginCheckResult {
  assertServerRuntime("validateStorefrontMutationOrigin");

  const rawOrigin = headers.get("origin");
  if (!rawOrigin || rawOrigin.trim().length === 0 || rawOrigin.trim().toLowerCase() === "null") {
    return {
      ok: false,
      code: "ORIGIN_REJECTED",
      detail: "Trusted same-origin Origin header is required.",
    };
  }

  let parsedOrigin: URL;
  try {
    parsedOrigin = new URL(rawOrigin.trim());
  } catch {
    return {
      ok: false,
      code: "ORIGIN_REJECTED",
      detail: "Malformed Origin header.",
    };
  }

  if (parsedOrigin.protocol !== "http:" && parsedOrigin.protocol !== "https:") {
    return {
      ok: false,
      code: "ORIGIN_REJECTED",
      detail: "Unsupported Origin protocol.",
    };
  }

  if (parsedOrigin.origin !== expectedOrigin) {
    return {
      ok: false,
      code: "ORIGIN_REJECTED",
      detail: "Cross-origin request rejected.",
    };
  }

  const rawReferer = headers.get("referer");
  if (rawReferer && rawReferer.trim().length > 0) {
    try {
      const refUrl = new URL(rawReferer.trim());
      if (refUrl.origin !== expectedOrigin) {
        return {
          ok: false,
          code: "ORIGIN_REJECTED",
          detail: "Cross-origin Referer rejected.",
        };
      }
    } catch {
      return {
        ok: false,
        code: "ORIGIN_REJECTED",
        detail: "Malformed Referer header.",
      };
    }
  }

  return { ok: true, origin: parsedOrigin.origin };
}

export function extractCsrfHeaderToken(headers: Headers): string | null {
  for (const [name, value] of headers.entries()) {
    if (name.toLowerCase() === "x-csrf-token") {
      const trimmed = value.trim();
      if (trimmed.length > 0 && trimmed.length <= 512 && !/[\r\n]/.test(trimmed)) {
        return trimmed;
      }
      return null;
    }
  }
  return null;
}
