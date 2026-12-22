import { assertServerRuntime, type ServerStorefrontEnv } from "../config/env.server";
import { resolveRequestScheme } from "../security/csrf";
import type { StorefrontBootstrapResult } from "../tenant/bootstrap";

assertServerRuntime("apps/storefront/src/lib/seo/canonical");

export type PublishedBootstrap = Extract<StorefrontBootstrapResult, { status: "PUBLISHED" }>;

function formatOrigin(scheme: "http" | "https", host: string, port: number | null): string {
  if (port === null || (scheme === "https" && port === 443) || (scheme === "http" && port === 80)) {
    return `${scheme}://${host}`;
  }
  return `${scheme}://${host}:${port}`;
}

/**
 * Resolves the trusted canonical origin (`scheme://host[:port]`) strictly from a backend-verified
 * `PUBLISHED` tenant bootstrap result and validated server configuration.
 *
 * Security invariants:
 * - Never reads raw browser `Host`, `Forwarded`, `X-Forwarded-Host`, `Origin`, or `Referer` directly;
 *   `bootstrap.host` has already passed `resolveIncomingStorefrontHost` AND HMAC-signed backend
 *   domain verification against `resolve_verified_domain`.
 * - In production on standard ports (`port === null` or `443`), canonical scheme is pinned to `https`
 *   so an untrusted `X-Forwarded-Proto: http` header can never downgrade canonical or sitemap URLs.
 */
export function resolveTrustedCanonicalOrigin(options: {
  readonly bootstrap: PublishedBootstrap;
  readonly env: ServerStorefrontEnv;
  readonly requestHeaders: Headers;
}): string {
  assertServerRuntime("resolveTrustedCanonicalOrigin");

  const { bootstrap, env, requestHeaders } = options;
  if (env.nodeEnv === "production" && (bootstrap.port === null || bootstrap.port === 443)) {
    return formatOrigin("https", bootstrap.host, null);
  }

  const defaultScheme = env.nodeEnv === "production" && !bootstrap.port ? "https" : "http";
  const scheme = resolveRequestScheme(
    `${defaultScheme}://${bootstrap.host}`,
    requestHeaders,
    env.trustForwardedHost,
  );
  return formatOrigin(scheme, bootstrap.host, bootstrap.port);
}

/**
 * Constructs a normalized, query-free, fragment-free canonical URL for a verified tenant origin.
 * Root path resolves to `${origin}/`; all non-root paths omit trailing slashes and percent-encode
 * individual path segments deterministically.
 */
export function buildCanonicalUrl(trustedOrigin: string, routePath: string): string {
  const parsedOrigin = new URL(trustedOrigin);
  if (
    (parsedOrigin.protocol !== "https:" && parsedOrigin.protocol !== "http:") ||
    parsedOrigin.username ||
    parsedOrigin.password ||
    parsedOrigin.search ||
    parsedOrigin.hash
  ) {
    throw new Error("Trusted canonical origin must be a clean http(s) origin.");
  }

  const rawPath = routePath.split("?")[0]!.split("#")[0]!.trim();
  const segments = rawPath
    .split("/")
    .map((segment) => segment.trim())
    .filter((segment) => segment.length > 0)
    .map((segment) => {
      try {
        return encodeURIComponent(decodeURIComponent(segment));
      } catch {
        return encodeURIComponent(segment);
      }
    });

  if (segments.length === 0) {
    return `${parsedOrigin.origin}/`;
  }

  return `${parsedOrigin.origin}/${segments.join("/")}`;
}
