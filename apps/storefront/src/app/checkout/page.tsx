import type { Metadata } from "next";
import { headers } from "next/headers";
import { notFound } from "next/navigation";
import { PublishedStorefrontShell } from "../../components/PublishedStorefrontShell";
import { StorefrontServiceErrorView } from "../../components/StorefrontServiceErrorView";
import { CheckoutPageView } from "../../components/checkout/CheckoutPageView";
import { loadServerStorefrontEnv } from "../../lib/config/env.server";
import { resolveSsrCartState } from "../../lib/cart/cart-server";
import { resolveSsrCartItemMediaMap } from "../../lib/cart/cart-media-server";
import { resolveSsrCheckoutAccountState } from "../../lib/checkout/checkout-server";
import { resolveStorefrontBrandName } from "../../lib/navigation/storefront-navigation";
import { resolvePageStyleDelivery } from "../../lib/security/csp";
import { resolveRequestScheme } from "../../lib/security/csrf";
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
      title: `Checkout | ${brand}`,
      robots: {
        index: false,
        follow: false,
      },
    };
  }

  return {
    title: "Checkout",
    robots: {
      index: false,
      follow: false,
    },
  };
}

export default async function StorefrontCheckoutPage() {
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

  const [session, initialCart] = await Promise.all([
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
  ]);

  const [initialMediaByItemId, initialAccountState] = await Promise.all([
    initialCart.cart && initialCart.cart.items.length > 0
      ? resolveSsrCartItemMediaMap({ headers: requestHeaders, env }, initialCart.cart.items)
      : Promise.resolve({}),
    resolveSsrCheckoutAccountState({
      session,
      headers: requestHeaders,
      resolvedHost: bootstrap.host,
      resolvedPort: bootstrap.port,
      scheme,
      env,
    }),
  ]);

  const brandName = resolveStorefrontBrandName(bootstrap.config);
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
      <CheckoutPageView
        brandName={brandName}
        initialMediaByItemId={initialMediaByItemId}
        initialAccountState={initialAccountState}
        cspNonce={cspNonce}
      />
    </PublishedStorefrontShell>
  );
}
