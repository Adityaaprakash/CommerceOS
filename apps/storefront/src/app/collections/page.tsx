import type { Metadata } from "next";
import { headers } from "next/headers";
import { notFound } from "next/navigation";
import { CollectionsIndexView } from "../../components/catalog/CollectionsIndexView";
import { PublishedStorefrontShell } from "../../components/PublishedStorefrontShell";
import { JsonLdScript } from "../../components/seo/JsonLdScript";
import { StorefrontServiceErrorView } from "../../components/StorefrontServiceErrorView";
import { loadServerStorefrontEnv } from "../../lib/config/env.server";
import { resolveStorefrontBrandName } from "../../lib/navigation/storefront-navigation";
import { extractRequestCspNonce, resolvePageStyleDelivery } from "../../lib/security/csp";
import { resolveRequestScheme } from "../../lib/security/csrf";
import { resolveSsrCartState } from "../../lib/cart/cart-server";
import { resolveTrustedCanonicalOrigin } from "../../lib/seo/canonical";
import { hasNonCanonicalQueryVariation } from "../../lib/seo/indexing-policy";
import {
  buildPublicRouteMetadata,
  buildUnavailableStorefrontMetadata,
  resolveBrandAndTagline,
} from "../../lib/seo/metadata";
import { buildBreadcrumbJsonLd } from "../../lib/seo/structured-data";
import { fetchPublishedCollections } from "../../lib/storefront/collections";
import { resolveStorefrontBootstrap } from "../../lib/tenant/bootstrap";
import { resolveSsrShopperSession } from "../../lib/tenant/session-resolver";

export const dynamic = "force-dynamic";

export interface CollectionsIndexPageProps {
  readonly searchParams?: Promise<Readonly<Record<string, string | string[] | undefined>>>;
}

export async function generateMetadata({
  searchParams,
}: CollectionsIndexPageProps = {}): Promise<Metadata> {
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
  return buildPublicRouteMetadata({
    bootstrap,
    env,
    requestHeaders,
    routeKind: "COLLECTIONS_INDEX",
    canonicalPath: "/collections",
    query: resolvedSearchParams,
    pageTitle: `Collections | ${brand}`,
    description: tagline
      ? `Browse published collections from ${brand}. ${tagline}`
      : `Browse published collections from ${brand}.`,
  });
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
  const scriptNonce = extractRequestCspNonce(requestHeaders);
  const breadcrumbJsonLd = !hasNonCanonicalQueryVariation("COLLECTIONS_INDEX", resolvedParams)
    ? buildBreadcrumbJsonLd({
        trustedOrigin: resolveTrustedCanonicalOrigin({ bootstrap, env, requestHeaders }),
        items: [
          { name: "Home", path: "/" },
          { name: "Collections", path: "/collections" },
        ],
      })
    : null;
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
      <JsonLdScript nonce={scriptNonce} data={breadcrumbJsonLd} />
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
