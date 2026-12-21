const ALLOWED_EXACT_PATHS = new Set([
  "/",
  "/products",
  "/collections",
  "/cart",
  "/checkout",
  "/account",
]);
const ALLOWED_PREFIXES = [
  "/products/",
  "/collections/",
  "/pages/",
  "/checkout/",
  "/account/",
] as const;
const DISALLOWED_PREFIXES = [
  "/auth",
  "/api",
  "/merchant",
  "/platform",
  "/actuator",
  "/internal",
  "/dev",
] as const;

function hasControlOrBackslash(input: string): boolean {
  for (let i = 0; i < input.length; i++) {
    const code = input.charCodeAt(i);
    if (code <= 0x1f || code === 0x7f || input[i] === "\\") {
      return true;
    }
  }
  return false;
}

/**
 * Resolves a validated same-origin storefront destination for post-auth redirects.
 * Rejects external URLs, protocol-relative URLs, encoded bypasses, backslashes, CRLF,
 * merchant/platform/API paths, and `/auth/*` redirect loops.
 */
export function resolveSafeAuthRedirect(
  rawNext: string | null | undefined,
  fallback = "/",
): string {
  const safeFallback = fallback === "/" || ALLOWED_EXACT_PATHS.has(fallback) ? fallback : "/";

  if (typeof rawNext !== "string") {
    return safeFallback;
  }
  const trimmed = rawNext.trim();
  if (trimmed.length === 0 || trimmed.length > 512) {
    return safeFallback;
  }
  if (hasControlOrBackslash(trimmed)) {
    return safeFallback;
  }
  if (!trimmed.startsWith("/") || trimmed.startsWith("//") || trimmed.includes("://")) {
    return safeFallback;
  }

  let decoded: string;
  try {
    decoded = decodeURIComponent(trimmed);
  } catch {
    return safeFallback;
  }
  if (
    hasControlOrBackslash(decoded) ||
    decoded.includes("..") ||
    decoded.startsWith("//") ||
    decoded.includes("://") ||
    /^(javascript|data|vbscript|file):/i.test(decoded)
  ) {
    return safeFallback;
  }

  let parsed: URL;
  try {
    parsed = new URL(trimmed, "https://storefront.invalid");
  } catch {
    return safeFallback;
  }
  if (parsed.origin !== "https://storefront.invalid" || parsed.username || parsed.password) {
    return safeFallback;
  }

  const pathname = parsed.pathname;
  const lowerPath = pathname.toLowerCase();

  for (const blocked of DISALLOWED_PREFIXES) {
    if (lowerPath === blocked || lowerPath.startsWith(`${blocked}/`)) {
      return safeFallback;
    }
  }

  const isAllowed =
    ALLOWED_EXACT_PATHS.has(pathname) ||
    ALLOWED_PREFIXES.some((prefix) => pathname.startsWith(prefix));
  if (!isAllowed) {
    return safeFallback;
  }

  // Strip sensitive query parameters (never carry auth/session/token credentials in redirect URLs)
  const sanitizedParams = new URLSearchParams();
  for (const [key, value] of parsed.searchParams.entries()) {
    const lk = key.toLowerCase();
    if (
      lk === "token" ||
      lk === "password" ||
      lk === "csrf" ||
      lk === "tenantid" ||
      lk === "tenant_id" ||
      lk === "session" ||
      lk === "next" ||
      lk === "returnurl"
    ) {
      return safeFallback;
    }
    if (value.length <= 200) {
      sanitizedParams.append(key, value);
    }
  }

  const search = sanitizedParams.toString();
  return search ? `${pathname}?${search}` : pathname;
}

export function buildLoginUrlWithNext(rawNext: string | null | undefined): string {
  const safeNext = resolveSafeAuthRedirect(rawNext, "/");
  if (safeNext === "/") {
    return "/auth/login";
  }
  return `/auth/login?next=${encodeURIComponent(safeNext)}`;
}
