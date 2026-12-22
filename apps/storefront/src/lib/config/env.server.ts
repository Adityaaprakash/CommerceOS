export type ServerAppEnv = "development" | "test" | "production";
export type StorefrontDeploymentEnv = "development" | "test" | "preview" | "production";

export interface ServerStorefrontEnv {
  readonly nodeEnv: ServerAppEnv;
  readonly deploymentEnv?: StorefrontDeploymentEnv;
  readonly allowPublicIndexing?: boolean;
  readonly backendOrigin: string;
  readonly internalHmacSecret: string | null;
  readonly baseDomain: string;
  readonly trustForwardedHost: boolean;
  readonly trustedProxyHosts: readonly string[];
  readonly requestTimeoutMs: number;
}

const DEFAULT_DEV_BACKEND_ORIGIN = "http://127.0.0.1:8080";
const DEFAULT_DEV_BASE_DOMAIN = "commerceos.local";
const DEFAULT_TIMEOUT_MS = 5000;
const MIN_TIMEOUT_MS = 100;
const MAX_TIMEOUT_MS = 30_000;
const MIN_HMAC_SECRET_BYTES = 32;

export function assertServerRuntime(moduleName = "server-only module"): void {
  if (typeof window !== "undefined" || typeof document !== "undefined") {
    throw new Error(`${moduleName} cannot be executed in a browser runtime.`);
  }
}

assertServerRuntime("apps/storefront/src/lib/config/env.server");

function parseNodeEnv(raw: string | undefined): ServerAppEnv {
  if (raw === "production" || raw === "test" || raw === "development") {
    return raw;
  }
  if (!raw || raw.trim() === "") {
    return "development";
  }
  throw new Error(`Unsupported NODE_ENV value: ${raw}`);
}

function parseBackendOrigin(raw: string | undefined, nodeEnv: ServerAppEnv): string {
  const candidate = raw?.trim();
  if (!candidate) {
    if (nodeEnv === "production") {
      throw new Error("STOREFRONT_BACKEND_ORIGIN is required in production.");
    }
    return DEFAULT_DEV_BACKEND_ORIGIN;
  }

  let parsed: URL;
  try {
    parsed = new URL(candidate);
  } catch {
    throw new Error("STOREFRONT_BACKEND_ORIGIN must be a valid http(s) origin URL.");
  }

  if (parsed.protocol !== "http:" && parsed.protocol !== "https:") {
    throw new Error("STOREFRONT_BACKEND_ORIGIN must use http or https protocol.");
  }
  if (parsed.username || parsed.password) {
    throw new Error("STOREFRONT_BACKEND_ORIGIN must not contain credentials.");
  }
  if ((parsed.pathname && parsed.pathname !== "/") || parsed.search || parsed.hash) {
    throw new Error("STOREFRONT_BACKEND_ORIGIN must be an origin without path, query, or hash.");
  }

  return parsed.origin;
}

function parseBase64HmacSecret(raw: string | undefined, nodeEnv: ServerAppEnv): string | null {
  const candidate = raw?.trim();
  if (!candidate) {
    if (nodeEnv === "production") {
      throw new Error("COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET is required in production.");
    }
    return null;
  }

  if (!/^[A-Za-z0-9+/]+={0,2}$/.test(candidate) || candidate.length % 4 !== 0) {
    throw new Error("COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET must be valid Base64.");
  }

  const decoded = Buffer.from(candidate, "base64");
  if (decoded.toString("base64") !== candidate) {
    throw new Error("COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET must be canonical Base64.");
  }
  if (decoded.length < MIN_HMAC_SECRET_BYTES) {
    throw new Error(
      `COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET must decode to at least ${MIN_HMAC_SECRET_BYTES} bytes.`,
    );
  }

  return candidate;
}

function parseBoolean(raw: string | undefined, defaultValue: boolean, name: string): boolean {
  const trimmed = raw?.trim().toLowerCase();
  if (!trimmed) {
    return defaultValue;
  }
  if (trimmed === "true") {
    return true;
  }
  if (trimmed === "false") {
    return false;
  }
  throw new Error(`${name} must be 'true' or 'false'.`);
}

function parseTimeoutMs(raw: string | undefined): number {
  const trimmed = raw?.trim();
  if (!trimmed) {
    return DEFAULT_TIMEOUT_MS;
  }
  if (!/^[0-9]+$/.test(trimmed)) {
    throw new Error("STOREFRONT_API_TIMEOUT_MS must be a positive integer.");
  }
  const value = Number.parseInt(trimmed, 10);
  if (value < MIN_TIMEOUT_MS || value > MAX_TIMEOUT_MS) {
    throw new Error(
      `STOREFRONT_API_TIMEOUT_MS must be between ${MIN_TIMEOUT_MS} and ${MAX_TIMEOUT_MS}.`,
    );
  }
  return value;
}

function parseBaseDomain(raw: string | undefined, nodeEnv: ServerAppEnv): string {
  const trimmed = raw?.trim().toLowerCase();
  if (!trimmed) {
    if (nodeEnv === "production") {
      throw new Error("COMMERCEOS_TENANCY_BASE_DOMAIN is required in production.");
    }
    return DEFAULT_DEV_BASE_DOMAIN;
  }
  if (!/^[a-z0-9.-]+\.[a-z]{2,}$/.test(trimmed) || trimmed.includes("..")) {
    throw new Error("COMMERCEOS_TENANCY_BASE_DOMAIN must be a valid domain name.");
  }
  return trimmed;
}

function parseTrustedProxyHosts(raw: string | undefined): readonly string[] {
  if (!raw || !raw.trim()) {
    return [];
  }
  return raw
    .split(",")
    .map((entry) => entry.trim().toLowerCase())
    .filter((entry) => entry.length > 0);
}

function parseDeploymentEnv(
  source: Readonly<Record<string, string | undefined>>,
  nodeEnv: ServerAppEnv,
): StorefrontDeploymentEnv {
  const raw = source.STOREFRONT_DEPLOYMENT_ENV?.trim().toLowerCase();
  if (raw) {
    if (raw === "development" || raw === "test" || raw === "preview" || raw === "production") {
      return raw;
    }
    throw new Error(
      "STOREFRONT_DEPLOYMENT_ENV must be 'development', 'test', 'preview', or 'production'.",
    );
  }
  if (source.VERCEL_ENV?.trim().toLowerCase() === "preview") {
    return "preview";
  }
  return nodeEnv;
}

function parseAllowPublicIndexing(
  source: Readonly<Record<string, string | undefined>>,
  nodeEnv: ServerAppEnv,
  deploymentEnv: StorefrontDeploymentEnv,
): boolean {
  const raw = source.STOREFRONT_PUBLIC_INDEXING?.trim().toLowerCase();
  if (raw) {
    if (raw === "true") {
      return deploymentEnv !== "preview";
    }
    if (raw === "false") {
      return false;
    }
    throw new Error("STOREFRONT_PUBLIC_INDEXING must be 'true' or 'false'.");
  }
  return nodeEnv === "production" && deploymentEnv === "production";
}

/**
 * Loads and validates server-only storefront configuration.
 * Never logs or echoes secret values in errors or diagnostics.
 */
export function loadServerStorefrontEnv(
  source: Readonly<Record<string, string | undefined>> = process.env,
): ServerStorefrontEnv {
  assertServerRuntime("loadServerStorefrontEnv");

  const nodeEnv = parseNodeEnv(source.NODE_ENV);
  const deploymentEnv = parseDeploymentEnv(source, nodeEnv);
  const allowPublicIndexing = parseAllowPublicIndexing(source, nodeEnv, deploymentEnv);
  const backendOrigin = parseBackendOrigin(source.STOREFRONT_BACKEND_ORIGIN, nodeEnv);
  const internalHmacSecret = parseBase64HmacSecret(
    source.COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET,
    nodeEnv,
  );
  const baseDomain = parseBaseDomain(source.COMMERCEOS_TENANCY_BASE_DOMAIN, nodeEnv);
  const trustForwardedHost = parseBoolean(
    source.STOREFRONT_TRUST_FORWARDED_HOST,
    false,
    "STOREFRONT_TRUST_FORWARDED_HOST",
  );
  const trustedProxyHosts = parseTrustedProxyHosts(source.STOREFRONT_TRUSTED_PROXY_HOSTS);
  const requestTimeoutMs = parseTimeoutMs(source.STOREFRONT_API_TIMEOUT_MS);

  return {
    nodeEnv,
    deploymentEnv,
    allowPublicIndexing,
    backendOrigin,
    internalHmacSecret,
    baseDomain,
    trustForwardedHost,
    trustedProxyHosts,
    requestTimeoutMs,
  };
}
