import type { Metadata } from "next";
import { headers } from "next/headers";
import { notFound } from "next/navigation";
import { StorefrontHome } from "../components/home/StorefrontHome";
import { PublishedStorefrontShell } from "../components/PublishedStorefrontShell";
import { JsonLdScript } from "../components/seo/JsonLdScript";
import { StorefrontServiceErrorView } from "../components/StorefrontServiceErrorView";
import { loadServerStorefrontEnv } from "../lib/config/env.server";
import { extractRequestCspNonce, resolvePageStyleDelivery } from "../lib/security/csp";
import { resolveRequestScheme } from "../lib/security/csrf";
import { resolveSsrCartState } from "../lib/cart/cart-server";
import { resolveTrustedCanonicalOrigin } from "../lib/seo/canonical";
import {
  buildPublicRouteMetadata,
  buildUnavailableStorefrontMetadata,
  resolveBrandAndTagline,
  sanitizeSeoText,
} from "../lib/seo/metadata";
import { buildOrganizationJsonLd, buildWebSiteJsonLd } from "../lib/seo/structured-data";
import { fetchPublishedStorefrontPage, fetchStorefrontHomepage } from "../lib/storefront/content";
import { resolveStorefrontBootstrap } from "../lib/tenant/bootstrap";
import { resolveSsrShopperSession } from "../lib/tenant/session-resolver";

export const dynamic = "force-dynamic";

export interface HomePageProps {
  readonly searchParams?: Promise<Readonly<Record<string, string | string[] | undefined>>>;
}

export async function generateMetadata({ searchParams }: HomePageProps = {}): Promise<Metadata> {
  const [resolvedSearchParams, requestHeaders] = await Promise.all([
    searchParams ?? Promise.resolve(undefined),
    headers(),
  ]);
  const env = loadServerStorefrontEnv();
  const bootstrap = await resolveStorefrontBootstrap({ headers: requestHeaders, env });

  if (bootstrap.status === "UNAVAILABLE") {
    notFound();
  }

  if (bootstrap.status === "UPSTREAM_ERROR") {
    return buildUnavailableStorefrontMetadata();
  }

  const { brand, tagline } = resolveBrandAndTagline(bootstrap.config);
  let seoTitle: string | null = null;
  let seoDescription: string | null = null;

  const hasHomePage = (bootstrap.config.publishedPageSlugs ?? []).some(
    (s) => s?.trim().toLowerCase() === "home",
  );
  if (hasHomePage) {
    const homePage = await fetchPublishedStorefrontPage({ headers: requestHeaders, env }, "home");
    if (homePage.status === "OK") {
      seoTitle = sanitizeSeoText(homePage.page.seo?.title, 120);
      seoDescription = sanitizeSeoText(homePage.page.seo?.description, 160);
    }
  }

  return buildPublicRouteMetadata({
    bootstrap,
    env,
    requestHeaders,
    routeKind: "HOME",
    canonicalPath: "/",
    query: resolvedSearchParams,
    pageTitle: seoTitle ?? (tagline ? `${brand} — ${tagline}` : brand),
    description: seoDescription ?? tagline ?? `Official online storefront for ${brand}.`,
  });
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
  const scriptNonce = extractRequestCspNonce(requestHeaders);
  const trustedOrigin = resolveTrustedCanonicalOrigin({ bootstrap, env, requestHeaders });

  return (
    <PublishedStorefrontShell
      config={bootstrap.config}
      resolvedHost={bootstrap.host}
      session={session}
      initialCart={initialCart}
      cspNonce={cspNonce}
      themeStylesheetHref={themeStylesheetHref}
    >
      <JsonLdScript
        nonce={scriptNonce}
        data={buildOrganizationJsonLd({ trustedOrigin, config: bootstrap.config })}
      />
      <JsonLdScript
        nonce={scriptNonce}
        data={buildWebSiteJsonLd({ trustedOrigin, config: bootstrap.config })}
      />
      <StorefrontHome config={bootstrap.config} model={homepage.model} />
    </PublishedStorefrontShell>
  );
}
