export type MerchantAppEnv = "development" | "test" | "production";

export interface MerchantRuntimeConfig {
  readonly appEnv: MerchantAppEnv;
  readonly apiBaseUrl: string;
  readonly platformBaseDomain?: string;
  readonly isProduction: boolean;
}

const HOSTNAME_RE =
  /^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)+$/;

function validatePlatformBaseDomain(rawDomain: string | undefined): string | undefined {
  const candidate = rawDomain?.trim().toLowerCase();
  if (!candidate) {
    return undefined;
  }
  if (!HOSTNAME_RE.test(candidate) || candidate.includes("..")) {
    throw new Error("VITE_PLATFORM_BASE_DOMAIN must be a valid bare hostname without scheme.");
  }
  return candidate;
}

const SECRET_ENV_KEY_RE =
  /(secret|password|token|private[_-]?key|hmac|kms|razorpay|shiprocket|redis|db_url|database)/i;

function normalizeEnvMode(rawMode: string | undefined): MerchantAppEnv {
  const normalized = (rawMode ?? "development").trim().toLowerCase();
  if (normalized === "production") {
    return "production";
  }
  if (normalized === "test") {
    return "test";
  }
  return "development";
}

function validateApiBaseUrl(rawUrl: string | undefined, appEnv: MerchantAppEnv): string {
  const candidate = rawUrl?.trim();

  if (!candidate) {
    if (appEnv === "production") {
      // Production builds may safely default to same-origin relative `/api/v1` (never localhost).
      return "/api/v1";
    }
    return "/api/v1";
  }

  if (candidate.startsWith("/")) {
    if (candidate.startsWith("//") || candidate.includes("..") || /[\r\n\s]/.test(candidate)) {
      throw new Error("VITE_API_BASE_URL relative path is invalid.");
    }
    return candidate.replace(/\/+$/, "") || "/api/v1";
  }

  let parsed: URL;
  try {
    parsed = new URL(candidate);
  } catch {
    throw new Error("VITE_API_BASE_URL must be a valid relative path or absolute URL.");
  }

  if (parsed.username || parsed.password || parsed.search || parsed.hash) {
    throw new Error("VITE_API_BASE_URL must not contain credentials, query strings, or fragments.");
  }

  if (appEnv === "production") {
    const hostname = parsed.hostname.toLowerCase();
    if (parsed.protocol !== "https:") {
      throw new Error(
        "Production VITE_API_BASE_URL must use HTTPS or a same-origin relative path.",
      );
    }
    if (hostname === "localhost" || hostname === "127.0.0.1" || hostname === "::1") {
      throw new Error("Production VITE_API_BASE_URL must not point to localhost or loopback.");
    }
  } else if (parsed.protocol !== "http:" && parsed.protocol !== "https:") {
    throw new Error("VITE_API_BASE_URL protocol must be http or https.");
  }

  return parsed.toString().replace(/\/+$/, "");
}

export function assertNoSecretEnvKeys(envRecord: Readonly<Record<string, unknown>>): void {
  for (const key of Object.keys(envRecord)) {
    if (!key.startsWith("VITE_")) {
      continue;
    }
    if (SECRET_ENV_KEY_RE.test(key)) {
      throw new Error(`Disallowed secret-like browser environment variable detected: ${key}`);
    }
  }
}

export function loadMerchantRuntimeConfig(
  rawEnv: Readonly<Record<string, unknown>> = import.meta.env as Readonly<Record<string, unknown>>,
): MerchantRuntimeConfig {
  assertNoSecretEnvKeys(rawEnv);
  const rawMode =
    typeof rawEnv.VITE_APP_ENV === "string" && rawEnv.VITE_APP_ENV.trim().length > 0
      ? rawEnv.VITE_APP_ENV
      : typeof rawEnv.MODE === "string"
        ? rawEnv.MODE
        : "development";
  const appEnv = normalizeEnvMode(rawMode);
  const rawApiBase =
    typeof rawEnv.VITE_API_BASE_URL === "string" ? rawEnv.VITE_API_BASE_URL : undefined;
  const rawBaseDomain =
    typeof rawEnv.VITE_PLATFORM_BASE_DOMAIN === "string"
      ? rawEnv.VITE_PLATFORM_BASE_DOMAIN
      : undefined;

  const platformBaseDomain = validatePlatformBaseDomain(rawBaseDomain);
  return {
    appEnv,
    apiBaseUrl: validateApiBaseUrl(rawApiBase, appEnv),
    ...(platformBaseDomain ? { platformBaseDomain } : {}),
    isProduction: appEnv === "production",
  };
}
