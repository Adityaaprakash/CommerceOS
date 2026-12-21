import type { Metadata } from "next";
import { headers } from "next/headers";
import { notFound } from "next/navigation";
import { PolicyPageView } from "../../../components/content/PolicyPageView";
import { PublishedStorefrontShell } from "../../../components/PublishedStorefrontShell";
import { StorefrontServiceErrorView } from "../../../components/StorefrontServiceErrorView";
import { loadServerStorefrontEnv } from "../../../lib/config/env.server";
import {
  buildStorefrontFooterData,
  resolveStorefrontBrandName,
} from "../../../lib/navigation/storefront-navigation";
import { resolvePageStyleDelivery } from "../../../lib/security/csp";
import { resolveRequestScheme } from "../../../lib/security/csrf";
import { resolveSsrCartState } from "../../../lib/cart/cart-server";
import { fetchStorefrontContentPage } from "../../../lib/storefront/pages";
import { normalizeContentSlug } from "../../../lib/storefront/presentation";
import { resolveStorefrontBootstrap } from "../../../lib/tenant/bootstrap";
import { resolveSsrShopperSession } from "../../../lib/tenant/session-resolver";

export const dynamic = "force-dynamic";

export interface ContentPageProps {
  readonly params: Promise<{ readonly slug: string }>;
}

export async function generateMetadata({ params }: ContentPageProps): Promise<Metadata> {
  const [{ slug: rawSlug }, requestHeaders] = await Promise.all([params, headers()]);
  const safeSlug = normalizeContentSlug(rawSlug);
  const bootstrap = await resolveStorefrontBootstrap({ headers: requestHeaders });

  if (bootstrap.status === "UNAVAILABLE" || !safeSlug || safeSlug === "home") {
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
    return {
      title: pageResult.page.seoTitle ?? `${pageResult.page.title} | ${brand}`,
      description:
        pageResult.page.seoDescription ?? `${pageResult.page.title} published by ${brand}.`,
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
      <PolicyPageView page={pageResult.page} publishedPages={footerData.publishedPages} />
    </PublishedStorefrontShell>
  );
}
