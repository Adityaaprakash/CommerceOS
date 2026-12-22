import type { Metadata } from "next";
import { headers } from "next/headers";
import { notFound, redirect } from "next/navigation";
import { Alert, Container, Section } from "@commerceos/ui";
import { PublishedStorefrontShell } from "../../../components/PublishedStorefrontShell";
import { StorefrontServiceErrorView } from "../../../components/StorefrontServiceErrorView";
import { AccountShell } from "../../../components/account/AccountShell";
import {
  ReturnsIndexView,
  type ReturnOrderEntry,
} from "../../../components/after-sales/ReturnsIndexView";
import { requireAuthenticatedAccountShell } from "../../../lib/account/account-server";
import {
  fetchSsrOrderExchanges,
  fetchSsrOrderReturns,
} from "../../../lib/after-sales/after-sales-server";
import { buildLoginUrlWithNext } from "../../../lib/auth/auth-redirects";
import { resolveSsrCartState } from "../../../lib/cart/cart-server";
import { resolveStorefrontBrandName } from "../../../lib/navigation/storefront-navigation";
import { fetchSsrShopperOrders } from "../../../lib/orders/orders-server";
import { resolvePageStyleDelivery } from "../../../lib/security/csp";
import { resolveStorefrontBootstrap } from "../../../lib/tenant/bootstrap";

export const dynamic = "force-dynamic";

export async function generateMetadata(): Promise<Metadata> {
  const requestHeaders = await headers();
  const bootstrap = await resolveStorefrontBootstrap({ headers: requestHeaders });
  if (bootstrap.status === "UNAVAILABLE") {
    notFound();
  }
  const title =
    bootstrap.status === "PUBLISHED"
      ? `Returns & exchanges | ${resolveStorefrontBrandName(bootstrap.config)}`
      : "Returns & exchanges";
  return { title, robots: { index: false, follow: false } };
}

export default async function AccountReturnsPage() {
  const requestHeaders = await headers();
  const guard = await requireAuthenticatedAccountShell(requestHeaders, "/account/returns");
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

  const [ordersRes, initialCart] = await Promise.all([
    fetchSsrShopperOrders(guard, null, 20),
    resolveSsrCartState({
      headers: requestHeaders,
      resolvedHost: guard.host,
      resolvedPort: guard.port,
      scheme: guard.scheme,
      env: guard.env,
    }),
  ]);

  if (ordersRes.status === "UNAUTHORIZED") {
    redirect(`${buildLoginUrlWithNext("/account/returns")}&reason=expired`);
  }

  let entries: ReturnOrderEntry[] = [];
  if (ordersRes.status === "OK") {
    const orders = (ordersRes.data.items ?? []).filter((o) => Boolean(o.orderId));
    entries = await Promise.all(
      orders.map(async (order) => {
        const [retRes, exRes] = await Promise.all([
          fetchSsrOrderReturns(guard, order.orderId!),
          fetchSsrOrderExchanges(guard, order.orderId!),
        ]);
        return {
          orderId: order.orderId!,
          orderNumber: order.orderNumber ?? order.orderId!,
          returns: retRes.status === "OK" ? retRes.data : [],
          exchanges: exRes.status === "OK" ? exRes.data : [],
        };
      }),
    );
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
        title="Returns & exchanges"
        description="Track return requests, inspection status, private evidence uploads, and equal-price exchanges across your recent orders."
      >
        {ordersRes.status !== "OK" ? (
          <Alert tone="warning" title="Unable to load returns">
            We could not load your returns right now. Please refresh the page.
          </Alert>
        ) : (
          <ReturnsIndexView entries={entries} />
        )}
      </AccountShell>
    </PublishedStorefrontShell>
  );
}
