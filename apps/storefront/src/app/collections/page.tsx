import type { Metadata } from "next";
import { headers } from "next/headers";
import { notFound } from "next/navigation";
import { CollectionsIndexView } from "../../components/catalog/CollectionsIndexView";
import { PublishedStorefrontShell } from "../../components/PublishedStorefrontShell";
import { StorefrontServiceErrorView } from "../../components/StorefrontServiceErrorView";
import { loadServerStorefrontEnv } from "../../lib/config/env.server";
import { resolveStorefrontBrandName } from "../../lib/navigation/storefront-navigation";
import { resolvePageStyleDelivery } from "../../lib/security/csp";
import { resolveRequestScheme } from "../../lib/security/csrf";
import { resolveSsrCartState } from "../../lib/cart/cart-server";
import { fetchPublishedCollections } from "../../lib/storefront/collections";
import { resolveStorefrontBootstrap } from "../../lib/tenant/bootstrap";
import { resolveSsrShopperSession } from "../../lib/tenant/session-resolver";

export const dynamic = "force-dynamic";

export async function generateMetadata(): Promise<Metadata> {
  const requestHeaders = await headers();
  const bootstrap = await resolveStorefrontBootstrap({ headers: requestHeaders });

  if (bootstrap.status === "UNAVAILABLE") {
    notFound();
  }

  if (bootstrap.status === "PUBLISHED") {
    const brand = resolveStorefrontBrandName(bootstrap.config);
    return {
      title: `Collections | ${brand}`,
      description: `Browse published collections from ${brand}.`,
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

export interface CollectionsIndexPageProps {
  readonly searchParams?: Promise<{ readonly cursor?: string | string[] }>;
}

export default async function CollectionsIndexPage({ searchParams }: CollectionsIndexPageProps) {
  const requestHeaders = await headers();
  const resolvedParams = searchParams ? await searchParams : undefined;
  const rawCursor = Array.isArray(resolvedParams?.cursor)
    ? resolvedParams.cursor[0]
    : resolvedParams?.cursor;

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

  const [session, initialCart, collectionsResult] = await Promise.all([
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
    fetchPublishedCollections(
      { headers: requestHeaders, env },
      { cursor: rawCursor ?? null, limit: 12 },
    ),
  ]);

  if (collectionsResult.status === "UNAVAILABLE") {
    notFound();
  }
  if (collectionsResult.status === "ERROR") {
    if (collectionsResult.httpStatus === 404) {
      notFound();
    }
    return <StorefrontServiceErrorView />;
  }

  const { cspNonce, themeStylesheetHref } = resolvePageStyleDelivery(requestHeaders);
  const brandName = resolveStorefrontBrandName(bootstrap.config);
  const tagline = bootstrap.config.theme?.settings?.footer?.tagline?.trim() || null;

  return (
    <PublishedStorefrontShell
      config={bootstrap.config}
      resolvedHost={bootstrap.host}
      session={session}
      initialCart={initialCart}
      cspNonce={cspNonce}
      themeStylesheetHref={themeStylesheetHref}
    >
      <CollectionsIndexView
        brandName={brandName}
        tagline={tagline}
        collections={collectionsResult.collections}
        hasActiveCursor={Boolean(rawCursor && rawCursor.trim().length > 0)}
        nextCursor={collectionsResult.nextCursor}
        hasMore={collectionsResult.hasMore}
      />
    </PublishedStorefrontShell>
  );
}
