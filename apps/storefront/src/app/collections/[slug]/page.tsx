import type { Metadata } from "next";
import { headers } from "next/headers";
import { notFound } from "next/navigation";
import { CollectionDetailView } from "../../../components/catalog/CollectionDetailView";
import { PublishedStorefrontShell } from "../../../components/PublishedStorefrontShell";
import { StorefrontServiceErrorView } from "../../../components/StorefrontServiceErrorView";
import { loadServerStorefrontEnv } from "../../../lib/config/env.server";
import { resolveStorefrontBrandName } from "../../../lib/navigation/storefront-navigation";
import { resolvePageStyleDelivery } from "../../../lib/security/csp";
import { resolveRequestScheme } from "../../../lib/security/csrf";
import { fetchPublishedCollectionDetail } from "../../../lib/storefront/collections";
import { normalizeContentSlug } from "../../../lib/storefront/presentation";
import { resolveStorefrontBootstrap } from "../../../lib/tenant/bootstrap";
import { resolveSsrShopperSession } from "../../../lib/tenant/session-resolver";

export const dynamic = "force-dynamic";

export interface CollectionDetailPageProps {
  readonly params: Promise<{ readonly slug: string }>;
  readonly searchParams?: Promise<{ readonly cursor?: string | string[] }>;
}

export async function generateMetadata({ params }: CollectionDetailPageProps): Promise<Metadata> {
  const { slug: rawSlug } = await params;
  const safeSlug = normalizeContentSlug(rawSlug);
  const requestHeaders = await headers();
  const bootstrap = await resolveStorefrontBootstrap({ headers: requestHeaders });

  if (bootstrap.status === "UNAVAILABLE" || !safeSlug) {
    notFound();
  }
  if (bootstrap.status === "UPSTREAM_ERROR") {
    return {
      title: "Storefront Temporarily Unavailable",
      robots: {
        index: false,
        follow: false,
      },
    };
  }

  const env = loadServerStorefrontEnv();
  const detail = await fetchPublishedCollectionDetail({ headers: requestHeaders, env }, safeSlug, {
    limit: 1,
  });

  if (detail.status === "UNAVAILABLE" || detail.status === "NOT_FOUND") {
    notFound();
  }

  if (detail.status === "OK") {
    const brand = resolveStorefrontBrandName(bootstrap.config);
    return {
      title: `${detail.collection.title} | ${brand}`,
      description: detail.collection.description ?? `${detail.collection.title} from ${brand}.`,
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
  const bootstrap = await resolveStorefrontBootstrap({ headers: requestHeaders });

  if (bootstrap.status === "UNAVAILABLE" || !safeSlug) {
    notFound();
  }
  if (bootstrap.status === "UPSTREAM_ERROR") {
    return <StorefrontServiceErrorView />;
  }

  const rawCursor = Array.isArray(resolvedParams?.cursor)
    ? resolvedParams.cursor[0]
    : resolvedParams?.cursor;

  const env = loadServerStorefrontEnv();
  const defaultScheme = env.nodeEnv === "production" && !bootstrap.port ? "https" : "http";
  const scheme = resolveRequestScheme(
    `${defaultScheme}://${bootstrap.host}`,
    requestHeaders,
    env.trustForwardedHost,
  );

  const [session, detailResult] = await Promise.all([
    resolveSsrShopperSession({
      headers: requestHeaders,
      resolvedHost: bootstrap.host,
      resolvedPort: bootstrap.port,
      scheme,
      env,
    }),
    fetchPublishedCollectionDetail({ headers: requestHeaders, env }, safeSlug, {
      cursor: rawCursor ?? null,
      limit: 12,
    }),
  ]);

  if (detailResult.status === "UNAVAILABLE" || detailResult.status === "NOT_FOUND") {
    notFound();
  }
  if (detailResult.status === "ERROR") {
    return <StorefrontServiceErrorView />;
  }

  const { cspNonce, themeStylesheetHref } = resolvePageStyleDelivery(requestHeaders);

  return (
    <PublishedStorefrontShell
      config={bootstrap.config}
      resolvedHost={bootstrap.host}
      session={session}
      cspNonce={cspNonce}
      themeStylesheetHref={themeStylesheetHref}
    >
      <CollectionDetailView
        collection={detailResult.collection}
        products={detailResult.products}
        hasActiveCursor={Boolean(rawCursor && rawCursor.trim().length > 0)}
        nextCursor={detailResult.nextCursor}
        hasMore={detailResult.hasMore}
      />
    </PublishedStorefrontShell>
  );
}
