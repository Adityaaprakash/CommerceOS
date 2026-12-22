import type { Metadata } from "next";
import { headers } from "next/headers";
import { notFound, redirect } from "next/navigation";
import { Alert, Container, Section } from "@commerceos/ui";
import { PublishedStorefrontShell } from "../../../components/PublishedStorefrontShell";
import { StorefrontServiceErrorView } from "../../../components/StorefrontServiceErrorView";
import { AccountShell } from "../../../components/account/AccountShell";
import { AddressBookView } from "../../../components/account/AddressBookView";
import {
  fetchSsrAccountAddresses,
  requireAuthenticatedAccountShell,
} from "../../../lib/account/account-server";
import { buildLoginUrlWithNext } from "../../../lib/auth/auth-redirects";
import { resolveSsrCartState } from "../../../lib/cart/cart-server";
import { resolveStorefrontBrandName } from "../../../lib/navigation/storefront-navigation";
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
      ? `Saved addresses | ${resolveStorefrontBrandName(bootstrap.config)}`
      : "Saved addresses";
  return { title, robots: { index: false, follow: false } };
}

export default async function AccountAddressesPage({
  searchParams,
}: {
  searchParams: Promise<Record<string, string | string[] | undefined>>;
}) {
  const [requestHeaders, resolvedSearch] = await Promise.all([headers(), searchParams]);
  const guard = await requireAuthenticatedAccountShell(requestHeaders, "/account/addresses");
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
            <Alert tone="warning" title="Addresses temporarily unavailable">
              We could not verify your session right now. Please refresh in a moment.
            </Alert>
          </Container>
        </Section>
      </PublishedStorefrontShell>
    );
  }

  const [addressesRes, initialCart] = await Promise.all([
    fetchSsrAccountAddresses(guard),
    resolveSsrCartState({
      headers: requestHeaders,
      resolvedHost: guard.host,
      resolvedPort: guard.port,
      scheme: guard.scheme,
      env: guard.env,
    }),
  ]);

  if (addressesRes.status === "UNAUTHORIZED") {
    redirect(`${buildLoginUrlWithNext("/account/addresses")}&reason=expired`);
  }

  const brandName = resolveStorefrontBrandName(guard.config);
  const fromCheckout = resolvedSearch.from === "checkout";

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
        activeSection="addresses"
        title="Saved addresses"
        description="Add, edit, remove, or choose a default India delivery address."
      >
        {addressesRes.status !== "OK" ? (
          <Alert tone="warning" title="Unable to load saved addresses">
            We could not load your address book right now. Please refresh the page.
          </Alert>
        ) : (
          <AddressBookView
            initialAddresses={Array.isArray(addressesRes.data.items) ? addressesRes.data.items : []}
            fromCheckout={fromCheckout}
          />
        )}
      </AccountShell>
    </PublishedStorefrontShell>
  );
}
