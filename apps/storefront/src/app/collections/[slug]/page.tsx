import type { Metadata } from "next";
import { headers } from "next/headers";
import { notFound } from "next/navigation";
import { CollectionDetailView } from "../../../components/catalog/CollectionDetailView";
import { PublishedStorefrontShell } from "../../../components/PublishedStorefrontShell";
import { JsonLdScript } from "../../../components/seo/JsonLdScript";
import { StorefrontServiceErrorView } from "../../../components/StorefrontServiceErrorView";
import { loadServerStorefrontEnv } from "../../../lib/config/env.server";
import { resolveStorefrontBrandName } from "../../../lib/navigation/storefront-navigation";
import { extractRequestCspNonce, resolvePageStyleDelivery } from "../../../lib/security/csp";
import { resolveRequestScheme } from "../../../lib/security/csrf";
import { resolveSsrCartState } from "../../../lib/cart/cart-server";
import { resolveTrustedCanonicalOrigin } from "../../../lib/seo/canonical";
import {
  buildPublicRouteMetadata,
  buildUnavailableStorefrontMetadata,
} from "../../../lib/seo/metadata";
import { buildBreadcrumbJsonLd } from "../../../lib/seo/structured-data";
import { buildCatalogFacetModel } from "../../../lib/storefront/catalog-filters";
import { fetchCatalogProducts } from "../../../lib/storefront/catalog-products";
import { DEFAULT_CATALOG_SORT } from "../../../lib/storefront/catalog-state";
import { parseCatalogSearchParams } from "../../../lib/storefront/catalog-url";
import { normalizeContentSlug } from "../../../lib/storefront/presentation";
import {
  getCachedPublishedCollectionDetail,
  getCachedStorefrontBootstrap,
} from "../../../lib/storefront/request-cache";
import { resolveSsrShopperSession } from "../../../lib/tenant/session-resolver";

export const dynamic = "force-dynamic";

export interface CollectionDetailPageProps {
  readonly params: Promise<{ readonly slug: string }>;
  readonly searchParams?: Promise<Record<string, string | string[] | undefined>>;
}

export async function generateMetadata({
  params,
  searchParams,
}: CollectionDetailPageProps): Promise<Metadata> {
  const [{ slug: rawSlug }, resolvedSearchParams, requestHeaders] = await Promise.all([
    params,
    searchParams ?? Promise.resolve(undefined),
    headers(),
  ]);
  const safeSlug = normalizeContentSlug(rawSlug);
  const env = loadServerStorefrontEnv();
  const bootstrap = await getCachedStorefrontBootstrap();

  if (bootstrap.status === "UNAVAILABLE" || !safeSlug) {
    notFound();
  }
  if (bootstrap.status === "UPSTREAM_ERROR") {
    return buildUnavailableStorefrontMetadata();
  }

  const parsedMetaUrl = parseCatalogSearchParams(resolvedSearchParams ?? {});
  const metaCursor =
    parsedMetaUrl.state.collection && parsedMetaUrl.state.collection !== safeSlug
      ? ""
      : (parsedMetaUrl.state.cursor ?? "");
  const detail = await getCachedPublishedCollectionDetail(safeSlug, 12, metaCursor);

  if (detail.status === "UNAVAILABLE" || detail.status === "NOT_FOUND") {
    notFound();
  }

  if (detail.status === "OK") {
    const brand = resolveStorefrontBrandName(bootstrap.config);
    const leadImage = detail.products[0]?.primaryImage;
    return buildPublicRouteMetadata({
      bootstrap,
      env,
      requestHeaders,
      routeKind: "COLLECTION_DETAIL",
      canonicalPath: `/collections/${detail.collection.slug}`,
      query: resolvedSearchParams,
      pageTitle: `${detail.collection.title} | ${brand}`,
      description: detail.collection.description ?? `${detail.collection.title} from ${brand}.`,
      images: leadImage ? [leadImage] : undefined,
    });
  }

  return buildUnavailableStorefrontMetadata();
}

export default async function CollectionDetailPage({
  params,
  searchParams,
}: CollectionDetailPageProps) {
  const [{ slug: rawSlug }, resolvedParams, requestHeaders] = await Promise.all([
    params,
    searchParams ?? Promise.resolve(undefined),
    headers(),
  ]);

  const safeSlug = normalizeContentSlug(rawSlug);
  const bootstrap = await getCachedStorefrontBootstrap();

  if (bootstrap.status === "UNAVAILABLE" || !safeSlug) {
    notFound();
  }
  if (bootstrap.status === "UPSTREAM_ERROR") {
    return <StorefrontServiceErrorView />;
  }

  const parsedUrl = parseCatalogSearchParams(resolvedParams ?? {});
  const discoveryState = {
    ...parsedUrl.state,
    collection: safeSlug,
    cursor:
      parsedUrl.state.collection && parsedUrl.state.collection !== safeSlug
        ? null
        : parsedUrl.state.cursor,
  };
  const hasDiscoveryFiltersOrSort = Boolean(
    discoveryState.q ||
    discoveryState.category ||
    discoveryState.attrs.length > 0 ||
    discoveryState.minPricePaise !== null ||
    discoveryState.maxPricePaise !== null ||
    discoveryState.sort !== DEFAULT_CATALOG_SORT,
  );

  const env = loadServerStorefrontEnv();
  const defaultScheme = env.nodeEnv === "production" && !bootstrap.port ? "https" : "http";
  const scheme = resolveRequestScheme(
    `${defaultScheme}://${bootstrap.host}`,
    requestHeaders,
    env.trustForwardedHost,
  );

  const sessionPromise = resolveSsrShopperSession({
    headers: requestHeaders,
    resolvedHost: bootstrap.host,
    resolvedPort: bootstrap.port,
    scheme,
    env,
  });
  const cartPromise = resolveSsrCartState({
    headers: requestHeaders,
    resolvedHost: bootstrap.host,
    resolvedPort: bootstrap.port,
    scheme,
    env,
  });

  const facets = buildCatalogFacetModel(bootstrap.config, [], {
    hideCollectionFilter: true,
  });
  const { cspNonce, themeStylesheetHref } = resolvePageStyleDelivery(requestHeaders);
  const scriptNonce = extractRequestCspNonce(requestHeaders);

  if (!hasDiscoveryFiltersOrSort) {
    const [session, initialCart, detailResult] = await Promise.all([
      sessionPromise,
      cartPromise,
      getCachedPublishedCollectionDetail(safeSlug, 12, discoveryState.cursor ?? ""),
    ]);

    if (detailResult.status === "UNAVAILABLE" || detailResult.status === "NOT_FOUND") {
      notFound();
    }
    if (detailResult.status === "ERROR") {
      return <StorefrontServiceErrorView />;
    }

    const breadcrumbJsonLd = !discoveryState.cursor
      ? buildBreadcrumbJsonLd({
          trustedOrigin: resolveTrustedCanonicalOrigin({ bootstrap, env, requestHeaders }),
          items: [
            { name: "Home", path: "/" },
            { name: "Collections", path: "/collections" },
            {
              name: detailResult.collection.title,
              path: `/collections/${detailResult.collection.slug}`,
            },
          ],
        })
      : null;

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
        <CollectionDetailView
          collection={detailResult.collection}
          products={detailResult.products}
          state={discoveryState}
          facets={facets}
          status="OK"
          invalidParams={parsedUrl.invalidParams}
          hasActiveCursor={Boolean(discoveryState.cursor)}
          nextCursor={detailResult.nextCursor}
          hasMore={detailResult.hasMore}
        />
      </PublishedStorefrontShell>
    );
  }

  const [session, initialCart, detailResult, productsResult] = await Promise.all([
    sessionPromise,
    cartPromise,
    getCachedPublishedCollectionDetail(safeSlug, 12, discoveryState.cursor ?? ""),
    fetchCatalogProducts({ headers: requestHeaders, env }, discoveryState),
  ]);

  if (
    detailResult.status === "UNAVAILABLE" ||
    detailResult.status === "NOT_FOUND" ||
    productsResult.status === "UNAVAILABLE"
  ) {
    notFound();
  }
  if (detailResult.status === "ERROR" || productsResult.status === "ERROR") {
    return <StorefrontServiceErrorView />;
  }

  return (
    <PublishedStorefrontShell
      config={bootstrap.config}
      resolvedHost={bootstrap.host}
      session={session}
      initialCart={initialCart}
      cspNonce={cspNonce}
      themeStylesheetHref={themeStylesheetHref}
    >
      {productsResult.status === "OK" ? (
        <CollectionDetailView
          collection={detailResult.collection}
          products={productsResult.products}
          state={discoveryState}
          facets={facets}
          status="OK"
          invalidParams={parsedUrl.invalidParams}
          hasActiveCursor={Boolean(discoveryState.cursor)}
          nextCursor={productsResult.nextCursor}
          hasMore={productsResult.hasMore}
        />
      ) : productsResult.status === "RATE_LIMITED" ? (
        <CollectionDetailView
          collection={detailResult.collection}
          products={[]}
          state={discoveryState}
          facets={facets}
          status="RATE_LIMITED"
          errorMessage={productsResult.message}
          retryAfterSeconds={productsResult.retryAfterSeconds}
          invalidParams={parsedUrl.invalidParams}
        />
      ) : (
        <CollectionDetailView
          collection={detailResult.collection}
          products={[]}
          state={discoveryState}
          facets={facets}
          status="INVALID_QUERY"
          errorReason={productsResult.reason}
          errorMessage={productsResult.message}
          invalidParams={parsedUrl.invalidParams}
        />
      )}
    </PublishedStorefrontShell>
  );
}
