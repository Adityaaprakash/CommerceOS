import type { Metadata } from "next";
import { headers } from "next/headers";
import { notFound, redirect } from "next/navigation";
import { Alert, Container, Section } from "@commerceos/ui";
import { PublishedStorefrontShell } from "../../components/PublishedStorefrontShell";
import { StorefrontServiceErrorView } from "../../components/StorefrontServiceErrorView";
import { AccountDashboardView } from "../../components/account/AccountDashboardView";
import { AccountShell } from "../../components/account/AccountShell";
import {
  fetchSsrAccountAddresses,
  fetchSsrAccountProfile,
  requireAuthenticatedAccountShell,
} from "../../lib/account/account-server";
import { buildLoginUrlWithNext } from "../../lib/auth/auth-redirects";
import { resolveSsrCartState } from "../../lib/cart/cart-server";
import { resolveStorefrontBrandName } from "../../lib/navigation/storefront-navigation";
import { resolvePageStyleDelivery } from "../../lib/security/csp";
import { resolveStorefrontBootstrap } from "../../lib/tenant/bootstrap";

export const dynamic = "force-dynamic";

export async function generateMetadata(): Promise<Metadata> {
  const requestHeaders = await headers();
  const bootstrap = await resolveStorefrontBootstrap({ headers: requestHeaders });
  if (bootstrap.status === "UNAVAILABLE") {
    notFound();
  }
  const title =
    bootstrap.status === "PUBLISHED"
      ? `My account | ${resolveStorefrontBrandName(bootstrap.config)}`
      : "My account";
  return { title, robots: { index: false, follow: false } };
}

export default async function AccountDashboardPage() {
  const requestHeaders = await headers();
  const guard = await requireAuthenticatedAccountShell(requestHeaders, "/account");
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
            <Alert tone="warning" title="Account temporarily unavailable">
              We could not verify your session right now. Please refresh in a moment.
            </Alert>
          </Container>
        </Section>
      </PublishedStorefrontShell>
    );
  }

  const [profileRes, addressesRes, initialCart] = await Promise.all([
    fetchSsrAccountProfile(guard),
    fetchSsrAccountAddresses(guard),
    resolveSsrCartState({
      headers: requestHeaders,
      resolvedHost: guard.host,
      resolvedPort: guard.port,
      scheme: guard.scheme,
      env: guard.env,
    }),
  ]);

  if (profileRes.status === "UNAUTHORIZED" || addressesRes.status === "UNAUTHORIZED") {
    redirect(`${buildLoginUrlWithNext("/account")}&reason=expired`);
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
        activeSection="overview"
        title="My account"
        description="Manage your contact profile and saved delivery addresses for faster checkout."
      >
        {profileRes.status !== "OK" ? (
          <Alert tone="warning" title="Unable to load account details">
            We could not load your profile details right now. Please refresh the page.
          </Alert>
        ) : (
          <AccountDashboardView
            profile={profileRes.data}
            addresses={
              addressesRes.status === "OK" && Array.isArray(addressesRes.data.items)
                ? addressesRes.data.items
                : []
            }
          />
        )}
      </AccountShell>
    </PublishedStorefrontShell>
  );
}
