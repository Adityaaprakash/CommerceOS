import type { Metadata } from "next";
import { headers } from "next/headers";
import { notFound } from "next/navigation";
import { StorefrontHome } from "../components/home/StorefrontHome";
import { PublishedStorefrontShell } from "../components/PublishedStorefrontShell";
import { StorefrontServiceErrorView } from "../components/StorefrontServiceErrorView";
import { loadServerStorefrontEnv } from "../lib/config/env.server";
import { resolvePageStyleDelivery } from "../lib/security/csp";
import { resolveRequestScheme } from "../lib/security/csrf";
import { resolveSsrCartState } from "../lib/cart/cart-server";
import { fetchStorefrontHomepage } from "../lib/storefront/content";
import { resolveStorefrontBootstrap } from "../lib/tenant/bootstrap";
import { resolveSsrShopperSession } from "../lib/tenant/session-resolver";

export const dynamic = "force-dynamic";

export async function generateMetadata(): Promise<Metadata> {
  const requestHeaders = await headers();
  const bootstrap = await resolveStorefrontBootstrap({ headers: requestHeaders });

  if (bootstrap.status === "UNAVAILABLE") {
    notFound();
  }

  if (bootstrap.status === "PUBLISHED") {
    const brand =
      bootstrap.config.theme?.settings?.brandName?.trim() ||
      bootstrap.config.merchant?.displayName?.trim() ||
      "Storefront";
    const description =
      bootstrap.config.theme?.settings?.footer?.tagline?.trim() || `${brand} storefront`;
    return {
      title: brand,
      description,
      robots: {
        index: false,
        follow: false,
      },
    };
  }

  return {
    title: "Storefront Temporarily Unavailable",
    robots: {
      index: false,
      follow: false,
    },
  };
}

export default async function StorefrontHomePage() {
  const requestHeaders = await headers();
  const bootstrap = await resolveStorefrontBootstrap({ headers: requestHeaders });

  if (bootstrap.status === "UNAVAILABLE") {
    notFound();
  }

  if (bootstrap.status === "UPSTREAM_ERROR") {
    return <StorefrontServiceErrorView />;
  }

  const env = loadServerStorefrontEnv();
  const defaultScheme = env.nodeEnv === "production" && !bootstrap.port ? "https" : "http";
  const scheme = resolveRequestScheme(
    `${defaultScheme}://${bootstrap.host}`,
    requestHeaders,
    env.trustForwardedHost,
  );

  const [session, initialCart, homepage] = await Promise.all([
    resolveSsrShopperSession({
      headers: requestHeaders,
      resolvedHost: bootstrap.host,
      resolvedPort: bootstrap.port,
      scheme,
      env,
    }),
    resolveSsrCartState({
      headers: requestHeaders,
      resolvedHost: bootstrap.host,
      resolvedPort: bootstrap.port,
      scheme,
      env,
    }),
    fetchStorefrontHomepage(
      {
        headers: requestHeaders,
        env,
      },
      bootstrap.config,
    ),
  ]);

  if (homepage.status === "UNAVAILABLE") {
    notFound();
  }

  if (homepage.status === "ERROR") {
    return <StorefrontServiceErrorView />;
  }

  const { cspNonce, themeStylesheetHref } = resolvePageStyleDelivery(requestHeaders);

  return (
    <PublishedStorefrontShell
      config={bootstrap.config}
      resolvedHost={bootstrap.host}
      session={session}
      initialCart={initialCart}
      cspNonce={cspNonce}
      themeStylesheetHref={themeStylesheetHref}
    >
      <StorefrontHome config={bootstrap.config} model={homepage.model} />
    </PublishedStorefrontShell>
  );
}
