import type { Metadata } from "next";
import { headers } from "next/headers";
import { notFound } from "next/navigation";
import { PublishedStorefrontShell } from "../../../components/PublishedStorefrontShell";
import { StorefrontServiceErrorView } from "../../../components/StorefrontServiceErrorView";
import { CheckoutConfirmationView } from "../../../components/checkout/CheckoutConfirmationView";
import { resolveSsrCartState } from "../../../lib/cart/cart-server";
import { resolveSsrOrderConfirmationStatus } from "../../../lib/checkout/checkout-server";
import { parseConfirmationPaymentStatusParam } from "../../../lib/checkout/payment-contract";
import { loadServerStorefrontEnv } from "../../../lib/config/env.server";
import { resolveStorefrontBrandName } from "../../../lib/navigation/storefront-navigation";
import { resolvePageStyleDelivery } from "../../../lib/security/csp";
import { resolveRequestScheme } from "../../../lib/security/csrf";
import { resolveStorefrontBootstrap } from "../../../lib/tenant/bootstrap";
import { resolveSsrShopperSession } from "../../../lib/tenant/session-resolver";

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
      title: `Order Confirmation | ${brand}`,
      robots: {
        index: false,
        follow: false,
      },
    };
  }

  return {
    title: "Order Confirmation",
    robots: {
      index: false,
      follow: false,
    },
  };
}

export default async function CheckoutConfirmationPage({
  searchParams,
}: {
  readonly searchParams: Promise<Record<string, string | string[] | undefined>>;
}) {
  const requestHeaders = await headers();
  const bootstrap = await resolveStorefrontBootstrap({ headers: requestHeaders });

  if (bootstrap.status === "UNAVAILABLE") {
    notFound();
  }
  if (bootstrap.status === "UPSTREAM_ERROR") {
    return <StorefrontServiceErrorView />;
  }

  const resolvedParams = await searchParams;
  const env = loadServerStorefrontEnv();
  const defaultScheme = env.nodeEnv === "production" && !bootstrap.port ? "https" : "http";
  const scheme = resolveRequestScheme(
    `${defaultScheme}://${bootstrap.host}`,
    requestHeaders,
    env.trustForwardedHost,
  );

  const [session, initialCart, confirmationResult] = await Promise.all([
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
    resolveSsrOrderConfirmationStatus({
      orderId: resolvedParams.orderId,
      headers: requestHeaders,
      resolvedHost: bootstrap.host,
      resolvedPort: bootstrap.port,
      scheme,
      env,
    }),
  ]);

  const brandName = resolveStorefrontBrandName(bootstrap.config);
  const { cspNonce, themeStylesheetHref } = resolvePageStyleDelivery(requestHeaders);
  const paymentStatusParam = parseConfirmationPaymentStatusParam(resolvedParams.paymentStatus);

  return (
    <PublishedStorefrontShell
      config={bootstrap.config}
      resolvedHost={bootstrap.host}
      session={session}
      initialCart={initialCart}
      cspNonce={cspNonce}
      themeStylesheetHref={themeStylesheetHref}
    >
      <CheckoutConfirmationView
        brandName={brandName}
        initialResult={confirmationResult}
        paymentStatusParam={paymentStatusParam}
        cspNonce={cspNonce}
      />
    </PublishedStorefrontShell>
  );
}
