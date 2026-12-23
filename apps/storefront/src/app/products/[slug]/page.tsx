import type { Metadata } from "next";
import { headers } from "next/headers";
import { notFound } from "next/navigation";
import { ProductDetailView } from "../../../components/product/ProductDetailView";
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
  extractPlainTextFromRichText,
} from "../../../lib/seo/metadata";
import { buildBreadcrumbJsonLd, buildProductJsonLd } from "../../../lib/seo/structured-data";
import { normalizeContentSlug } from "../../../lib/storefront/presentation";
import { fetchPublishedProductDetail } from "../../../lib/storefront/product-detail";
import { resolveStorefrontBootstrap } from "../../../lib/tenant/bootstrap";
import { resolveSsrShopperSession } from "../../../lib/tenant/session-resolver";

export const dynamic = "force-dynamic";

export interface ProductDetailPageProps {
  readonly params: Promise<{ readonly slug: string }>;
  readonly searchParams?: Promise<Readonly<Record<string, string | string[] | undefined>>>;
}

function readSingleQueryParam(
  query: Readonly<Record<string, string | string[] | undefined>> | undefined,
  key: string,
): string | null {
  if (!query) {
    return null;
  }
  const value = query[key];
  if (typeof value === "string") {
    return value;
  }
  if (Array.isArray(value) && typeof value[0] === "string") {
    return value[0];
  }
  return null;
}

export async function generateMetadata({
  params,
  searchParams,
}: ProductDetailPageProps): Promise<Metadata> {
  const [{ slug: rawSlug }, resolvedSearchParams, requestHeaders] = await Promise.all([
    params,
    searchParams ?? Promise.resolve(undefined),
    headers(),
  ]);
  const safeSlug = normalizeContentSlug(rawSlug);
  const env = loadServerStorefrontEnv();
  const bootstrap = await resolveStorefrontBootstrap({ headers: requestHeaders, env });

  if (bootstrap.status === "UNAVAILABLE" || !safeSlug) {
    notFound();
  }
  if (bootstrap.status === "UPSTREAM_ERROR") {
    return buildUnavailableStorefrontMetadata();
  }

  const detail = await fetchPublishedProductDetail({ headers: requestHeaders, env }, safeSlug);

  if (detail.status === "UNAVAILABLE" || detail.status === "NOT_FOUND") {
    notFound();
  }

  if (detail.status === "OK") {
    const brand = resolveStorefrontBrandName(bootstrap.config);
    const richExcerpt = extractPlainTextFromRichText(detail.product.descriptionDocument, 160);
    const description =
      richExcerpt ?? detail.product.description ?? `${detail.product.title} from ${brand}.`;

    return buildPublicRouteMetadata({
      bootstrap,
      env,
      requestHeaders,
      routeKind: "PRODUCT_DETAIL",
      canonicalPath: `/products/${detail.product.slug}`,
      query: resolvedSearchParams,
      pageTitle: `${detail.product.title} | ${brand}`,
      description,
      images: detail.product.images,
    });
  }

  return buildUnavailableStorefrontMetadata();
}

export default async function ProductDetailPage({ params, searchParams }: ProductDetailPageProps) {
  const [{ slug: rawSlug }, resolvedSearchParams, requestHeaders] = await Promise.all([
    params,
    searchParams ?? Promise.resolve(undefined),
    headers(),
  ]);
  const safeSlug = normalizeContentSlug(rawSlug);
  const bootstrap = await resolveStorefrontBootstrap({ headers: requestHeaders });

  if (bootstrap.status === "UNAVAILABLE" || !safeSlug) {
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

  const [session, initialCart, productResult] = await Promise.all([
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
    fetchPublishedProductDetail({ headers: requestHeaders, env }, safeSlug),
  ]);

  if (productResult.status === "UNAVAILABLE" || productResult.status === "NOT_FOUND") {
    notFound();
  }
  if (productResult.status === "ERROR") {
    return <StorefrontServiceErrorView />;
  }

  const { cspNonce, themeStylesheetHref } = resolvePageStyleDelivery(requestHeaders);
  const scriptNonce = extractRequestCspNonce(requestHeaders);
  const trustedOrigin = resolveTrustedCanonicalOrigin({ bootstrap, env, requestHeaders });
  const brandName = resolveStorefrontBrandName(bootstrap.config);
  const breadcrumbJsonLd = buildBreadcrumbJsonLd({
    trustedOrigin,
    items: [
      { name: "Home", path: "/" },
      { name: "Catalog", path: "/products" },
      { name: productResult.product.title, path: `/products/${productResult.product.slug}` },
    ],
  });
  const productJsonLd = buildProductJsonLd({
    trustedOrigin,
    product: productResult.product,
    brandName,
  });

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
      <JsonLdScript nonce={scriptNonce} data={productJsonLd} />
      <ProductDetailView
        product={productResult.product}
        brandName={brandName}
        publishedPageSlugs={bootstrap.config.publishedPageSlugs ?? []}
        initialSkuParam={readSingleQueryParam(resolvedSearchParams, "sku")}
        initialVariantIdParam={readSingleQueryParam(resolvedSearchParams, "variant")}
      />
    </PublishedStorefrontShell>
  );
}
