import type { Metadata } from "next";
import { headers } from "next/headers";
import { notFound } from "next/navigation";
import { PolicyPageView } from "../../../components/content/PolicyPageView";
import { PublishedStorefrontShell } from "../../../components/PublishedStorefrontShell";
import { JsonLdScript } from "../../../components/seo/JsonLdScript";
import { StorefrontServiceErrorView } from "../../../components/StorefrontServiceErrorView";
import { loadServerStorefrontEnv } from "../../../lib/config/env.server";
import {
  buildStorefrontFooterData,
  resolveStorefrontBrandName,
} from "../../../lib/navigation/storefront-navigation";
import { extractRequestCspNonce, resolvePageStyleDelivery } from "../../../lib/security/csp";
import { resolveRequestScheme } from "../../../lib/security/csrf";
import { resolveSsrCartState } from "../../../lib/cart/cart-server";
import { resolveTrustedCanonicalOrigin } from "../../../lib/seo/canonical";
import {
  buildPublicRouteMetadata,
  buildUnavailableStorefrontMetadata,
  extractPlainTextFromRichText,
} from "../../../lib/seo/metadata";
import { buildBreadcrumbJsonLd } from "../../../lib/seo/structured-data";
import { fetchStorefrontContentPage } from "../../../lib/storefront/pages";
import { normalizeContentSlug } from "../../../lib/storefront/presentation";
import { resolveStorefrontBootstrap } from "../../../lib/tenant/bootstrap";
import { resolveSsrShopperSession } from "../../../lib/tenant/session-resolver";

export const dynamic = "force-dynamic";

export interface ContentPageProps {
  readonly params: Promise<{ readonly slug: string }>;
  readonly searchParams?: Promise<Readonly<Record<string, string | string[] | undefined>>>;
}

export async function generateMetadata({
  params,
  searchParams,
}: ContentPageProps): Promise<Metadata> {
  const [{ slug: rawSlug }, resolvedSearchParams, requestHeaders] = await Promise.all([
    params,
    searchParams ?? Promise.resolve(undefined),
    headers(),
  ]);
  const safeSlug = normalizeContentSlug(rawSlug);
  const env = loadServerStorefrontEnv();
  const bootstrap = await resolveStorefrontBootstrap({ headers: requestHeaders, env });

  if (bootstrap.status === "UNAVAILABLE" || !safeSlug || safeSlug === "home") {
    notFound();
  }
  if (bootstrap.status === "UPSTREAM_ERROR") {
    return buildUnavailableStorefrontMetadata();
  }

  const pageResult = await fetchStorefrontContentPage(
    { headers: requestHeaders, env },
    safeSlug,
    bootstrap.config,
  );

  if (pageResult.status === "UNAVAILABLE" || pageResult.status === "NOT_FOUND") {
    notFound();
  }

  if (pageResult.status === "OK") {
    const brand = resolveStorefrontBrandName(bootstrap.config);
    const bodyExcerpt = extractPlainTextFromRichText(pageResult.page.richText, 160);
    return buildPublicRouteMetadata({
      bootstrap,
      env,
      requestHeaders,
      routeKind: "CONTENT_PAGE",
      canonicalPath: `/pages/${pageResult.page.slug}`,
      query: resolvedSearchParams,
      pageTitle: pageResult.page.seoTitle ?? `${pageResult.page.title} | ${brand}`,
      description:
        pageResult.page.seoDescription ??
        bodyExcerpt ??
        `${pageResult.page.title} published by ${brand}.`,
      openGraphType: "article",
    });
  }

  return buildUnavailableStorefrontMetadata();
}

export default async function StorefrontContentPage({ params }: ContentPageProps) {
  const [{ slug: rawSlug }, requestHeaders] = await Promise.all([params, headers()]);
  const safeSlug = normalizeContentSlug(rawSlug);
  const bootstrap = await resolveStorefrontBootstrap({ headers: requestHeaders });

  if (bootstrap.status === "UNAVAILABLE" || !safeSlug || safeSlug === "home") {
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

  const [session, initialCart, pageResult] = await Promise.all([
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
    fetchStorefrontContentPage({ headers: requestHeaders, env }, safeSlug, bootstrap.config),
  ]);

  if (pageResult.status === "UNAVAILABLE" || pageResult.status === "NOT_FOUND") {
    notFound();
  }
  if (pageResult.status === "ERROR") {
    return <StorefrontServiceErrorView />;
  }

  const { cspNonce, themeStylesheetHref } = resolvePageStyleDelivery(requestHeaders);
  const scriptNonce = extractRequestCspNonce(requestHeaders);
  const breadcrumbJsonLd = buildBreadcrumbJsonLd({
    trustedOrigin: resolveTrustedCanonicalOrigin({ bootstrap, env, requestHeaders }),
    items: [
      { name: "Home", path: "/" },
      { name: pageResult.page.title, path: `/pages/${pageResult.page.slug}` },
    ],
  });
  const footerData = buildStorefrontFooterData(bootstrap.config);

  return (
    <PublishedStorefrontShell
      config={bootstrap.config}
      resolvedHost={bootstrap.host}
      session={session}
      initialCart={initialCart}
      cspNonce={cspNonce}
      themeStylesheetHref={themeStylesheetHref}
    >
      <JsonLdScript nonce={scriptNonce} data={breadcrumbJsonLd} />
      <PolicyPageView page={pageResult.page} publishedPages={footerData.publishedPages} />
    </PublishedStorefrontShell>
  );
}
