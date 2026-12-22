import type { Metadata } from "next";
import Link from "next/link";
import { headers } from "next/headers";
import { notFound, redirect } from "next/navigation";
import { Alert, Button, Container, EmptyState, Section } from "@commerceos/ui";
import { PublishedStorefrontShell } from "../../../../components/PublishedStorefrontShell";
import { StorefrontServiceErrorView } from "../../../../components/StorefrontServiceErrorView";
import { AccountShell } from "../../../../components/account/AccountShell";
import { ReturnCreateView } from "../../../../components/after-sales/ReturnCreateView";
import { requireAuthenticatedAccountShell } from "../../../../lib/account/account-server";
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
      ? `Request return | ${resolveStorefrontBrandName(bootstrap.config)}`
      : "Request return";
  return { title, robots: { index: false, follow: false } };
}

export default async function AccountReturnCreatePage({
  searchParams,
}: {
  searchParams: Promise<Record<string, string | string[] | undefined>>;
}) {
  const [requestHeaders, resolved] = await Promise.all([headers(), searchParams]);
  const rawOrderId = typeof resolved.orderId === "string" ? resolved.orderId : "";
  const nextPath = rawOrderId
    ? `/account/returns/new?orderId=${encodeURIComponent(rawOrderId)}`
    : "/account/returns/new";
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
            <Alert tone="warning" title="Returns temporarily unavailable">
              We could not verify your session right now. Please refresh in a moment.
            </Alert>
          </Container>
        </Section>
      </PublishedStorefrontShell>
    );
  }

  const [detailRes, initialCart] = await Promise.all([
    rawOrderId ? fetchSsrShopperOrderDetail(guard, rawOrderId) : Promise.resolve(null),
    resolveSsrCartState({
      headers: requestHeaders,
      resolvedHost: guard.host,
      resolvedPort: guard.port,
      scheme: guard.scheme,
      env: guard.env,
    }),
  ]);

  if (detailRes && detailRes.status === "UNAUTHORIZED") {
    redirect(`${buildLoginUrlWithNext(nextPath)}&reason=expired`);
  }
  if (detailRes && detailRes.status === "NOT_FOUND") {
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
        title="Request return"
        description="Select eligible delivered items and your preferred resolution."
      >
        {!detailRes ? (
          <EmptyState
            title="Select an order first"
            description="Open a delivered order from your order history to initiate a return request."
            action={
              <Button asChild variant="primary">
                <Link href="/account/orders" prefetch={false}>
                  View orders
                </Link>
              </Button>
            }
          />
        ) : detailRes.status !== "OK" ? (
          <Alert tone="warning" title="Unable to load order">
            We could not load this order right now. Please refresh the page.
          </Alert>
        ) : (
          <ReturnCreateView order={detailRes.data} />
        )}
      </AccountShell>
    </PublishedStorefrontShell>
  );
}
