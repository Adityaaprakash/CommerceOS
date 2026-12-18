import { safeRelativePathSchema } from "@commerceos/validation";

export type StorefrontAppEnv = "development" | "test" | "production";

export interface PublicStorefrontEnv {
  readonly appEnv: StorefrontAppEnv;
  readonly apiBasePath: string;
}

function normalizeAppEnv(raw: string | undefined): StorefrontAppEnv {
  if (raw === "production" || raw === "test" || raw === "development") {
    return raw;
  }
  return "development";
}

/**
 * Loads strictly public, browser-safe storefront configuration from `NEXT_PUBLIC_*` variables.
 * Never reads server-only secrets, backend origins, or signing keys.
 */
export function getPublicStorefrontEnv(
  source: Readonly<Record<string, string | undefined>> = {
    NODE_ENV: process.env.NODE_ENV,
    NEXT_PUBLIC_STOREFRONT_API_BASE_PATH: process.env.NEXT_PUBLIC_STOREFRONT_API_BASE_PATH,
  },
): PublicStorefrontEnv {
  const rawBasePath = source.NEXT_PUBLIC_STOREFRONT_API_BASE_PATH?.trim() || "/api/v1";
  const parsedPath = safeRelativePathSchema.safeParse(rawBasePath);
  if (!parsedPath.success) {
    throw new Error("Invalid NEXT_PUBLIC_STOREFRONT_API_BASE_PATH: must be a safe relative path.");
  }

  return {
    appEnv: normalizeAppEnv(source.NODE_ENV),
    apiBasePath: parsedPath.data.replace(/\/+$/, "") || "/",
  };
}
