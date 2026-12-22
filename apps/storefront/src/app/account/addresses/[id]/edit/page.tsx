import type { Metadata } from "next";
import { headers } from "next/headers";
import { notFound, redirect } from "next/navigation";
import { Alert, Container, Section } from "@commerceos/ui";
import { PublishedStorefrontShell } from "../../../../../components/PublishedStorefrontShell";
import { StorefrontServiceErrorView } from "../../../../../components/StorefrontServiceErrorView";
import { AccountAddressForm } from "../../../../../components/account/AccountAddressForm";
import { AccountShell } from "../../../../../components/account/AccountShell";
import {
  fetchSsrAccountAddress,
  requireAuthenticatedAccountShell,
} from "../../../../../lib/account/account-server";
import { buildLoginUrlWithNext } from "../../../../../lib/auth/auth-redirects";
import { resolveSsrCartState } from "../../../../../lib/cart/cart-server";
import { resolveStorefrontBrandName } from "../../../../../lib/navigation/storefront-navigation";
import { resolvePageStyleDelivery } from "../../../../../lib/security/csp";
import { resolveStorefrontBootstrap } from "../../../../../lib/tenant/bootstrap";

export const dynamic = "force-dynamic";

export async function generateMetadata(): Promise<Metadata> {
  const requestHeaders = await headers();
  const bootstrap = await resolveStorefrontBootstrap({ headers: requestHeaders });
  if (bootstrap.status === "UNAVAILABLE") {
    notFound();
  }
  const title =
    bootstrap.status === "PUBLISHED"
      ? `Edit address | ${resolveStorefrontBrandName(bootstrap.config)}`
      : "Edit address";
  return { title, robots: { index: false, follow: false } };
}

export default async function AccountEditAddressPage({
  params,
}: {
  params: Promise<{ id: string }>;
}) {
  const [requestHeaders, resolvedParams] = await Promise.all([headers(), params]);
  const addressId = resolvedParams.id;
  const currentPath = `/account/addresses/${encodeURIComponent(addressId)}/edit`;
  const guard = await requireAuthenticatedAccountShell(requestHeaders, currentPath);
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

  const [addressRes, initialCart] = await Promise.all([
    fetchSsrAccountAddress(guard, addressId),
    resolveSsrCartState({
      headers: requestHeaders,
      resolvedHost: guard.host,
      resolvedPort: guard.port,
      scheme: guard.scheme,
      env: guard.env,
    }),
  ]);

  if (addressRes.status === "UNAUTHORIZED") {
    redirect(`${buildLoginUrlWithNext(currentPath)}&reason=expired`);
  }
  if (addressRes.status === "NOT_FOUND") {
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
        activeSection="addresses"
        title="Edit delivery address"
        description="Update recipient details or location for this saved delivery address."
      >
        {addressRes.status !== "OK" ? (
          <Alert tone="warning" title="Unable to load address">
            We could not load this address right now. Please refresh the page.
          </Alert>
        ) : (
          <AccountAddressForm mode="edit" initialAddress={addressRes.data} />
        )}
      </AccountShell>
    </PublishedStorefrontShell>
  );
}
