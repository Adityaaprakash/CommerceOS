import type { Metadata } from "next";
import { headers } from "next/headers";
import { notFound, redirect } from "next/navigation";
import { Alert, Container, Section } from "@commerceos/ui";
import { PublishedStorefrontShell } from "../../../../components/PublishedStorefrontShell";
import { StorefrontServiceErrorView } from "../../../../components/StorefrontServiceErrorView";
import { AccountShell } from "../../../../components/account/AccountShell";
import { ReturnDetailView } from "../../../../components/after-sales/ReturnDetailView";
import { requireAuthenticatedAccountShell } from "../../../../lib/account/account-server";
import {
  fetchSsrOrderExchanges,
  fetchSsrOrderReturns,
} from "../../../../lib/after-sales/after-sales-server";
import { buildLoginUrlWithNext } from "../../../../lib/auth/auth-redirects";
import { resolveSsrCartState } from "../../../../lib/cart/cart-server";
import { resolveStorefrontBrandName } from "../../../../lib/navigation/storefront-navigation";
import { fetchSsrShopperOrderDetail } from "../../../../lib/orders/orders-server";
import { resolvePageStyleDelivery } from "../../../../lib/security/csp";
import { resolveStorefrontBootstrap } from "../../../../lib/tenant/bootstrap";

export const dynamic = "force-dynamic";

export async function generateMetadata(): Promise<Metadata> {
  const requestHeaders = await headers();
  const bootstrap = await resolveStorefrontBootstrap({ headers: requestHeaders });
  if (bootstrap.status === "UNAVAILABLE") {
    notFound();
  }
  const title =
    bootstrap.status === "PUBLISHED"
      ? `Return details | ${resolveStorefrontBrandName(bootstrap.config)}`
      : "Return details";
  return { title, robots: { index: false, follow: false } };
}

export default async function AccountReturnDetailPage({
  params,
  searchParams,
}: {
  params: Promise<{ returnId: string }>;
  searchParams: Promise<Record<string, string | string[] | undefined>>;
}) {
  const [{ returnId }, resolved, requestHeaders] = await Promise.all([
    params,
    searchParams,
    headers(),
  ]);
  const orderId = typeof resolved.orderId === "string" ? resolved.orderId : "";
  const nextPath = `/account/returns/${encodeURIComponent(returnId)}${
    orderId ? `?orderId=${encodeURIComponent(orderId)}` : ""
  }`;
  const guard = await requireAuthenticatedAccountShell(requestHeaders, nextPath);
  if (guard.status === "UNAVAILABLE") {
    notFound();
  }
  if (guard.status === "UPSTREAM_ERROR") {
    return <StorefrontServiceErrorView />;
  }

  const styleDelivery = resolvePageStyleDelivery(requestHeaders);

  if (guard.status === "AUTH_UNAVAILABLE") {
    return (
      <PublishedStorefrontShell
        config={guard.config}
        resolvedHost={guard.host}
        session={guard.session}
        cspNonce={styleDelivery.cspNonce}
        themeStylesheetHref={styleDelivery.themeStylesheetHref}
      >
        <Section spacing="lg">
          <Container>
            <Alert tone="warning" title="Return temporarily unavailable">
              We could not verify your session right now. Please refresh in a moment.
            </Alert>
          </Container>
        </Section>
      </PublishedStorefrontShell>
    );
  }

  if (!orderId) {
    notFound();
  }

  const [detailRes, returnsRes, exchangesRes, initialCart] = await Promise.all([
    fetchSsrShopperOrderDetail(guard, orderId),
    fetchSsrOrderReturns(guard, orderId),
    fetchSsrOrderExchanges(guard, orderId),
    resolveSsrCartState({
      headers: requestHeaders,
      resolvedHost: guard.host,
      resolvedPort: guard.port,
      scheme: guard.scheme,
      env: guard.env,
    }),
  ]);

  if (detailRes.status === "UNAUTHORIZED" || returnsRes.status === "UNAUTHORIZED") {
    redirect(`${buildLoginUrlWithNext(nextPath)}&reason=expired`);
  }
  if (detailRes.status === "NOT_FOUND" || returnsRes.status === "NOT_FOUND") {
    notFound();
  }

  const matchedReturn =
    returnsRes.status === "OK"
      ? returnsRes.data.find((r) => r.id?.toLowerCase() === returnId.trim().toLowerCase())
      : null;

  if (detailRes.status === "OK" && returnsRes.status === "OK" && !matchedReturn) {
    notFound();
  }

  const brandName = resolveStorefrontBrandName(guard.config);

  return (
    <PublishedStorefrontShell
      config={guard.config}
      resolvedHost={guard.host}
      session={guard.session}
      initialCart={initialCart}
      cspNonce={styleDelivery.cspNonce}
      themeStylesheetHref={styleDelivery.themeStylesheetHref}
    >
      <AccountShell
        brandName={brandName}
        activeSection="returns"
        title="Return details"
        description="Track inspection outcomes, upload private evidence, and review linked exchanges."
      >
        {detailRes.status !== "OK" || !matchedReturn ? (
          <Alert tone="warning" title="Unable to load return details">
            We could not load this return request right now. Please refresh the page.
          </Alert>
        ) : (
          <ReturnDetailView
            order={detailRes.data}
            initialReturn={matchedReturn}
            exchanges={exchangesRes.status === "OK" ? exchangesRes.data : []}
            allowLoopbackHttpDownload={guard.scheme === "http"}
          />
        )}
      </AccountShell>
    </PublishedStorefrontShell>
  );
}
