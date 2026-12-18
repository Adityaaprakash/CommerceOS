import { assertServerRuntime } from "../config/env.server";
import { hasClientTenantOverrideHeader } from "../security/headers";
import { normalizeStorefrontHostHeader } from "./host-normalization";

assertServerRuntime("apps/storefront/src/lib/tenant/host-resolution");

export type HostResolutionFailureReason =
  | "TENANT_OVERRIDE_REJECTED"
  | "INVALID_HOST"
  | "UNTRUSTED_FORWARDED_HOST";

export type HostResolutionResult =
  | {
      readonly ok: true;
      readonly host: string;
      readonly port: number | null;
      readonly source: "host" | "forwarded-host";
    }
  | {
      readonly ok: false;
      readonly reason: HostResolutionFailureReason;
    };

export interface ResolveIncomingHostInput {
  readonly headers: Headers;
  readonly trustForwardedHost: boolean;
  readonly trustedProxyHosts?: readonly string[];
  readonly baseDomain?: string;
}

function getHeaderCaseInsensitive(headers: Headers, targetName: string): string | null {
  const lowerTarget = targetName.toLowerCase();
  const matches: string[] = [];
  for (const [key, value] of headers.entries()) {
    if (key.toLowerCase() === lowerTarget) {
      matches.push(value);
    }
  }
  if (matches.length === 0) {
    return null;
  }
  if (matches.length > 1) {
    throw new Error(`Duplicate ${targetName} headers are rejected.`);
  }
  return matches[0]!.trim();
}

function isTrustedProxyPeer(headers: Headers, trustedProxyHosts: readonly string[]): boolean {
  if (trustedProxyHosts.length === 0) {
    return true;
  }
  const forwardedBy = getHeaderCaseInsensitive(headers, "x-forwarded-by");
  const realIp = getHeaderCaseInsensitive(headers, "x-real-ip");
  const candidate = (forwardedBy ?? realIp ?? "").toLowerCase();
  return candidate.length > 0 && trustedProxyHosts.includes(candidate);
}

function isControlPlaneHost(normalizedHost: string, baseDomain?: string): boolean {
  if (normalizedHost === "localhost" || normalizedHost === "127.0.0.1") {
    return true;
  }
  if (baseDomain) {
    const cleanBase = baseDomain.trim().toLowerCase();
    if (normalizedHost === `app.${cleanBase}` || normalizedHost === `admin.${cleanBase}`) {
      return true;
    }
  }
  return false;
}

/**
 * Resolves and validates the storefront hostname from incoming HTTP headers according to the
 * deployment trust model. Never trusts arbitrary X-Forwarded-Host or client X-Tenant-Id overrides.
 */
export function resolveIncomingStorefrontHost(
  input: ResolveIncomingHostInput,
): HostResolutionResult {
  assertServerRuntime("resolveIncomingStorefrontHost");

  if (hasClientTenantOverrideHeader(input.headers)) {
    return { ok: false, reason: "TENANT_OVERRIDE_REJECTED" };
  }

  let rawForwardedHost: string | null;
  let rawHost: string | null;
  try {
    rawForwardedHost = getHeaderCaseInsensitive(input.headers, "x-forwarded-host");
    rawHost = getHeaderCaseInsensitive(input.headers, "host");
  } catch {
    return { ok: false, reason: "INVALID_HOST" };
  }

  if (
    input.trustForwardedHost &&
    rawForwardedHost &&
    isTrustedProxyPeer(input.headers, input.trustedProxyHosts ?? [])
  ) {
    try {
      const parsedFwd = normalizeStorefrontHostHeader(rawForwardedHost);
      if (isControlPlaneHost(parsedFwd.host, input.baseDomain)) {
        return { ok: false, reason: "INVALID_HOST" };
      }
      return { ok: true, host: parsedFwd.host, port: parsedFwd.port, source: "forwarded-host" };
    } catch {
      return { ok: false, reason: "INVALID_HOST" };
    }
  }

  if (!rawHost) {
    return { ok: false, reason: "INVALID_HOST" };
  }

  try {
    const parsed = normalizeStorefrontHostHeader(rawHost);
    if (isControlPlaneHost(parsed.host, input.baseDomain)) {
      return { ok: false, reason: "INVALID_HOST" };
    }
    return { ok: true, host: parsed.host, port: parsed.port, source: "host" };
  } catch {
    return { ok: false, reason: "INVALID_HOST" };
  }
}
