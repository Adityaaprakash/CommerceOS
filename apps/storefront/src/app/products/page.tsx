import type { Metadata } from "next";
import { headers } from "next/headers";
import { notFound } from "next/navigation";
import { ProductsCatalogView } from "../../components/catalog/ProductsCatalogView";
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
import { buildCatalogFacetModel } from "../../lib/storefront/catalog-filters";
import { fetchCatalogProducts } from "../../lib/storefront/catalog-products";
import { parseCatalogSearchParams } from "../../lib/storefront/catalog-url";
import { fetchPublishedCollections } from "../../lib/storefront/collections";
import { resolveStorefrontBootstrap } from "../../lib/tenant/bootstrap";
import { resolveSsrShopperSession } from "../../lib/tenant/session-resolver";

export const dynamic = "force-dynamic";

export interface ProductsPageProps {
  readonly searchParams?: Promise<Record<string, string | string[] | undefined>>;
}

export async function generateMetadata({
  searchParams,
}: ProductsPageProps = {}): Promise<Metadata> {
  const [resolvedSearchParams, requestHeaders] = await Promise.all([
    searchParams ? searchParams : Promise.resolve({}),
    headers(),
  ]);
  const env = loadServerStorefrontEnv();
  const bootstrap = await resolveStorefrontBootstrap({ headers: requestHeaders, env });

  if (bootstrap.status === "UNAVAILABLE") {
    notFound();
  }

  const parsedUrl = parseCatalogSearchParams(resolvedSearchParams);
  const query = parsedUrl.state.q;

  if (bootstrap.status === "UPSTREAM_ERROR") {
    return buildUnavailableStorefrontMetadata(query ? `Search: ${query}` : "Catalog");
  }

  const { brand, tagline } = resolveBrandAndTagline(bootstrap.config);
  const description = query
    ? `Search results for "${query}" from ${brand}.`
    : tagline
      ? `Browse published products from ${brand}. ${tagline}`
      : `Browse published products from ${brand}.`;

  return buildPublicRouteMetadata({
    bootstrap,
    env,
    requestHeaders,
    routeKind: "PRODUCTS_INDEX",
    canonicalPath: "/products",
    query: resolvedSearchParams,
    pageTitle: query ? `Search: ${query} | ${brand}` : `Catalog | ${brand}`,
    description,
  });
}

export default async function StorefrontProductsPage({ searchParams }: ProductsPageProps) {
  const [resolvedSearchParams, requestHeaders] = await Promise.all([
    searchParams ? searchParams : Promise.resolve({}),
    headers(),
  ]);

  const bootstrap = await resolveStorefrontBootstrap({ headers: requestHeaders });

  if (bootstrap.status === "UNAVAILABLE") {
    notFound();
  }
  if (bootstrap.status === "UPSTREAM_ERROR") {
    return <StorefrontServiceErrorView />;
  }

  const parsedUrl = parseCatalogSearchParams(resolvedSearchParams);
  const env = loadServerStorefrontEnv();
  const defaultScheme = env.nodeEnv === "production" && !bootstrap.port ? "https" : "http";
  const scheme = resolveRequestScheme(
    `${defaultScheme}://${bootstrap.host}`,
    requestHeaders,
    env.trustForwardedHost,
  );

  const [session, initialCart, productsResult, collectionsResult] = await Promise.all([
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
    fetchCatalogProducts({ headers: requestHeaders, env }, parsedUrl.state),
    fetchPublishedCollections({ headers: requestHeaders, env }, { limit: 24 }),
  ]);

  if (productsResult.status === "UNAVAILABLE") {
    notFound();
  }
  if (productsResult.status === "ERROR") {
    return <StorefrontServiceErrorView />;
  }

  const facets = buildCatalogFacetModel(
    bootstrap.config,
    collectionsResult.status === "OK" ? collectionsResult.collections : [],
  );
  const { cspNonce, themeStylesheetHref } = resolvePageStyleDelivery(requestHeaders);
  const scriptNonce = extractRequestCspNonce(requestHeaders);
  const emitBreadcrumbJsonLd =
    productsResult.status === "OK" &&
    !hasNonCanonicalQueryVariation("PRODUCTS_INDEX", resolvedSearchParams);
  const breadcrumbJsonLd = emitBreadcrumbJsonLd
    ? buildBreadcrumbJsonLd({
        trustedOrigin: resolveTrustedCanonicalOrigin({ bootstrap, env, requestHeaders }),
        items: [
          { name: "Home", path: "/" },
          { name: "Catalog", path: "/products" },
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
      {productsResult.status === "OK" ? (
        <ProductsCatalogView
          brandName={brandName}
          tagline={tagline}
          state={parsedUrl.state}
          facets={facets}
          products={productsResult.products}
          status="OK"
          invalidParams={parsedUrl.invalidParams}
          hasMore={productsResult.hasMore}
          nextCursor={productsResult.nextCursor}
        />
      ) : productsResult.status === "RATE_LIMITED" ? (
        <ProductsCatalogView
          brandName={brandName}
          tagline={tagline}
          state={parsedUrl.state}
          facets={facets}
          products={[]}
          status="RATE_LIMITED"
          errorMessage={productsResult.message}
          retryAfterSeconds={productsResult.retryAfterSeconds}
          invalidParams={parsedUrl.invalidParams}
        />
      ) : (
        <ProductsCatalogView
          brandName={brandName}
          tagline={tagline}
          state={parsedUrl.state}
          facets={facets}
          products={[]}
          status="INVALID_QUERY"
          errorReason={productsResult.reason}
          errorMessage={productsResult.message}
          invalidParams={parsedUrl.invalidParams}
        />
      )}
    </PublishedStorefrontShell>
  );
}
