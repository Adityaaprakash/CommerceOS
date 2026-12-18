import crypto from "node:crypto";
import { assertServerRuntime } from "../config/env.server";
import { normalizeStorefrontHostHeader } from "../tenant/host-normalization";

assertServerRuntime("apps/storefront/src/lib/security/hmac");

export const HEADER_INTERNAL_HOST = "X-Internal-Tenant-Host" as const;
export const HEADER_INTERNAL_TIMESTAMP = "X-Internal-Tenant-Timestamp" as const;
export const HEADER_INTERNAL_SIGNATURE = "X-Internal-Tenant-Signature" as const;

const DOMAIN_PREFIX = "STOREFRONT_HOST";
const MIN_SECRET_BYTES = 32;
const DEFAULT_TTL_SECONDS = 120;
const DEFAULT_FUTURE_SKEW_SECONDS = 30;

export interface SignInternalTenantHostInput {
  readonly base64Secret: string;
  readonly method: string;
  readonly requestUriPath: string;
  readonly host: string;
  readonly nowMs?: number;
}

export interface SignedInternalTenantHeaders {
  readonly normalizedHost: string;
  readonly timestamp: string;
  readonly signature: string;
  readonly headers: Readonly<Record<string, string>>;
}

function decodeValidHmacSecret(base64Secret: string): Buffer {
  if (typeof base64Secret !== "string" || base64Secret.trim().length === 0) {
    throw new Error("Internal tenant HMAC signing secret is not configured.");
  }
  const trimmed = base64Secret.trim();
  if (!/^[A-Za-z0-9+/]+={0,2}$/.test(trimmed) || trimmed.length % 4 !== 0) {
    throw new Error("Internal tenant HMAC signing secret has invalid encoding.");
  }
  const decoded = Buffer.from(trimmed, "base64");
  if (decoded.toString("base64") !== trimmed || decoded.length < MIN_SECRET_BYTES) {
    throw new Error("Internal tenant HMAC signing secret does not meet minimum key length.");
  }
  return decoded;
}

function validateUriPathForSigning(requestUriPath: string): string {
  if (
    typeof requestUriPath !== "string" ||
    !requestUriPath.startsWith("/") ||
    requestUriPath.includes("?") ||
    requestUriPath.includes("#")
  ) {
    throw new Error(
      "Signed request URI path must be a pathname starting with '/' without query or fragment.",
    );
  }
  return requestUriPath;
}

export function buildCanonicalHostMacPayload(
  method: string,
  requestUriPath: string,
  epochSeconds: string,
  normalizedHost: string,
): string {
  return `${DOMAIN_PREFIX}\n${method}\n${requestUriPath}\n${epochSeconds}\n${normalizedHost}`;
}

/**
 * Signs internal storefront ingress headers conforming strictly to Spring Boot
 * `InternalHostSignatureVerifier`.
 */
export function signInternalTenantHost(
  input: SignInternalTenantHostInput,
): SignedInternalTenantHeaders {
  assertServerRuntime("signInternalTenantHost");

  const secret = decodeValidHmacSecret(input.base64Secret);
  const method = input.method.trim().toUpperCase();
  if (!method) {
    throw new Error("HTTP method is required for internal host signing.");
  }
  const uriPath = validateUriPathForSigning(input.requestUriPath);
  const normalizedHost = normalizeStorefrontHostHeader(input.host).host;
  const epochSeconds = Math.floor((input.nowMs ?? Date.now()) / 1000);
  const timestamp = String(epochSeconds);

  const payload = buildCanonicalHostMacPayload(method, uriPath, timestamp, normalizedHost);
  const signature = crypto.createHmac("sha256", secret).update(payload, "utf8").digest("hex");

  return {
    normalizedHost,
    timestamp,
    signature,
    headers: {
      [HEADER_INTERNAL_HOST]: normalizedHost,
      [HEADER_INTERNAL_TIMESTAMP]: timestamp,
      [HEADER_INTERNAL_SIGNATURE]: signature,
    },
  };
}

export interface VerifyInternalTenantHostInput {
  readonly base64Secret: string;
  readonly method: string;
  readonly requestUriPath: string;
  readonly rawHost: string;
  readonly rawTimestamp: string;
  readonly rawSignature: string;
  readonly nowMs?: number;
  readonly ttlSeconds?: number;
  readonly futureSkewSeconds?: number;
}

/**
 * Independent verifier mirroring `InternalHostSignatureVerifier.verify` for deterministic tests.
 */
export function verifyInternalTenantHostSignature(input: VerifyInternalTenantHostInput): boolean {
  assertServerRuntime("verifyInternalTenantHostSignature");

  let secret: Buffer;
  let normalizedHost: string;
  try {
    secret = decodeValidHmacSecret(input.base64Secret);
    normalizedHost = normalizeStorefrontHostHeader(input.rawHost).host;
    validateUriPathForSigning(input.requestUriPath);
  } catch {
    return false;
  }

  const trimmedTs = input.rawTimestamp.trim();
  if (!/^-?[0-9]+$/.test(trimmedTs)) {
    return false;
  }
  const signedAtSec = Number.parseInt(trimmedTs, 10);
  const nowSec = Math.floor((input.nowMs ?? Date.now()) / 1000);
  const ttl = input.ttlSeconds ?? DEFAULT_TTL_SECONDS;
  const skew = input.futureSkewSeconds ?? DEFAULT_FUTURE_SKEW_SECONDS;
  if (signedAtSec < nowSec - ttl || signedAtSec > nowSec + skew) {
    return false;
  }

  const sigHex = input.rawSignature.trim().toLowerCase();
  if (!/^[0-9a-f]{64}$/.test(sigHex)) {
    return false;
  }

  const method = input.method.trim().toUpperCase();
  if (!method) {
    return false;
  }
  const payload = buildCanonicalHostMacPayload(
    method,
    input.requestUriPath,
    String(signedAtSec),
    normalizedHost,
  );
  const expected = crypto.createHmac("sha256", secret).update(payload, "utf8").digest();
  const provided = Buffer.from(sigHex, "hex");
  return expected.length === provided.length && crypto.timingSafeEqual(expected, provided);
}
