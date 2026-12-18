import type { StorefrontConfigResponse } from "@commerceos/api-client";
import type { SsrShopperSession } from "../auth/session-types";
import { assertServerRuntime, loadServerStorefrontEnv } from "../config/env.server";
import { resolveRequestScheme } from "../security/csrf";
import { resolveStorefrontBootstrap } from "../tenant/bootstrap";
import { resolveSsrShopperSession } from "../tenant/session-resolver";

assertServerRuntime("apps/storefront/src/lib/storefront/ssr-shell");

export type StorefrontShellContextResult =
  | {
      readonly status: "PUBLISHED";
      readonly host: string;
      readonly port: number | null;
      readonly scheme: "http" | "https";
      readonly config: StorefrontConfigResponse;
      readonly session: SsrShopperSession;
      readonly cspNonce: string | undefined;
    }
  | { readonly status: "UNAVAILABLE" }
  | { readonly status: "UPSTREAM_ERROR"; readonly httpStatus: number };

export async function resolveStorefrontShellContext(
  requestHeaders: Headers,
): Promise<StorefrontShellContextResult> {
  assertServerRuntime("resolveStorefrontShellContext");

  const bootstrap = await resolveStorefrontBootstrap({ headers: requestHeaders });
  if (bootstrap.status === "UNAVAILABLE") {
    return { status: "UNAVAILABLE" };
  }
  if (bootstrap.status === "UPSTREAM_ERROR") {
    return { status: "UPSTREAM_ERROR", httpStatus: bootstrap.httpStatus };
  }

  const env = loadServerStorefrontEnv();
  const defaultScheme = env.nodeEnv === "production" && !bootstrap.port ? "https" : "http";
  const scheme = resolveRequestScheme(
    `${defaultScheme}://${bootstrap.host}`,
    requestHeaders,
    env.trustForwardedHost,
  );
  const session = await resolveSsrShopperSession({
    headers: requestHeaders,
    resolvedHost: bootstrap.host,
    resolvedPort: bootstrap.port,
    scheme,
    env,
  });
  const cspNonce = requestHeaders.get("x-nonce") ?? undefined;

  return {
    status: "PUBLISHED",
    host: bootstrap.host,
    port: bootstrap.port,
    scheme,
    config: bootstrap.config,
    session,
    cspNonce,
  };
}
