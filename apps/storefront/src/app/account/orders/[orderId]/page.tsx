import type { Metadata } from "next";
import { headers } from "next/headers";
import { notFound, redirect } from "next/navigation";
import { Alert, Container, Section } from "@commerceos/ui";
import { PublishedStorefrontShell } from "../../../../components/PublishedStorefrontShell";
import { StorefrontServiceErrorView } from "../../../../components/StorefrontServiceErrorView";
import { AccountShell } from "../../../../components/account/AccountShell";
import { OrderAfterSalesPanel } from "../../../../components/after-sales/OrderAfterSalesPanel";
import { OrderDetailView } from "../../../../components/orders/OrderDetailView";
import { requireAuthenticatedAccountShell } from "../../../../lib/account/account-server";
import {
  fetchSsrOrderCancellations,
  fetchSsrOrderExchanges,
  fetchSsrOrderReturns,
} from "../../../../lib/after-sales/after-sales-server";
import { buildLoginUrlWithNext } from "../../../../lib/auth/auth-redirects";
import { resolveSsrCartState } from "../../../../lib/cart/cart-server";
import { resolveStorefrontBrandName } from "../../../../lib/navigation/storefront-navigation";
import {
  fetchSsrShopperOrderCreditNotes,
  fetchSsrShopperOrderDetail,
  fetchSsrShopperOrderInvoices,
  fetchSsrShopperOrderPayments,
  fetchSsrShopperOrderShipments,
} from "../../../../lib/orders/orders-server";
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
      ? `Order details | ${resolveStorefrontBrandName(bootstrap.config)}`
      : "Order details";
  return { title, robots: { index: false, follow: false } };
}

export default async function AccountOrderDetailPage({
  params,
}: {
  params: Promise<{ orderId: string }>;
}) {
  const [{ orderId }, requestHeaders] = await Promise.all([params, headers()]);
  const nextPath = `/account/orders/${encodeURIComponent(orderId)}`;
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
            <Alert tone="warning" title="Order temporarily unavailable">
              We could not verify your session right now. Please refresh in a moment.
            </Alert>
          </Container>
        </Section>
      </PublishedStorefrontShell>
    );
  }

  const [
    detailRes,
    shipmentsRes,
    paymentsRes,
    invoicesRes,
    creditNotesRes,
    cancellationsRes,
    returnsRes,
    exchangesRes,
    initialCart,
  ] = await Promise.all([
    fetchSsrShopperOrderDetail(guard, orderId),
    fetchSsrShopperOrderShipments(guard, orderId),
    fetchSsrShopperOrderPayments(guard, orderId),
    fetchSsrShopperOrderInvoices(guard, orderId),
    fetchSsrShopperOrderCreditNotes(guard, orderId),
    fetchSsrOrderCancellations(guard, orderId),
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

  if (
    detailRes.status === "UNAUTHORIZED" ||
    shipmentsRes.status === "UNAUTHORIZED" ||
    paymentsRes.status === "UNAUTHORIZED"
  ) {
    redirect(`${buildLoginUrlWithNext(nextPath)}&reason=expired`);
  }

  if (detailRes.status === "NOT_FOUND") {
    notFound();
  }

  const brandName = resolveStorefrontBrandName(guard.config);
  const title =
    detailRes.status === "OK" && detailRes.data.orderNumber
      ? `Order ${detailRes.data.orderNumber}`
      : "Order details";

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
        activeSection="orders"
        title={title}
        description="Immutable order snapshot, shipment tracking events, payment status, and GST documents."
      >
        {detailRes.status !== "OK" ? (
          <Alert tone="warning" title="Unable to load order details">
            We could not load this order right now. Please refresh the page.
          </Alert>
        ) : (
          <OrderDetailView
            order={detailRes.data}
            shipments={shipmentsRes.status === "OK" ? shipmentsRes.data : []}
            paymentSummary={paymentsRes.status === "OK" ? paymentsRes.data : null}
            initialInvoices={
              invoicesRes.status === "OK" && Array.isArray(invoicesRes.data.items)
                ? invoicesRes.data.items
                : []
            }
            initialCreditNotes={creditNotesRes.status === "OK" ? creditNotesRes.data : null}
            showFinancialDocuments
            allowLoopbackHttpDownload={guard.scheme === "http"}
            afterSalesSlot={
              <OrderAfterSalesPanel
                order={detailRes.data}
                initialCancellations={cancellationsRes.status === "OK" ? cancellationsRes.data : []}
                initialReturns={returnsRes.status === "OK" ? returnsRes.data : []}
                initialExchanges={exchangesRes.status === "OK" ? exchangesRes.data : []}
              />
            }
          />
        )}
      </AccountShell>
    </PublishedStorefrontShell>
  );
}
