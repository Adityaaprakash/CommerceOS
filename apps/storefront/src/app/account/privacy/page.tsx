import type { Metadata } from "next";
import { headers } from "next/headers";
import { notFound, redirect } from "next/navigation";
import { Alert, Container, Section } from "@commerceos/ui";
import { PublishedStorefrontShell } from "../../../components/PublishedStorefrontShell";
import { StorefrontServiceErrorView } from "../../../components/StorefrontServiceErrorView";
import { AccountShell } from "../../../components/account/AccountShell";
import { PrivacyRequestsView } from "../../../components/privacy/PrivacyRequestsView";
import { requireAuthenticatedAccountShell } from "../../../lib/account/account-server";
import { buildLoginUrlWithNext } from "../../../lib/auth/auth-redirects";
import { resolveSsrCartState } from "../../../lib/cart/cart-server";
import { resolveStorefrontBrandName } from "../../../lib/navigation/storefront-navigation";
import { fetchSsrPrivacyRequests } from "../../../lib/privacy/privacy-server";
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
      ? `Privacy & data | ${resolveStorefrontBrandName(bootstrap.config)}`
      : "Privacy & data";
  return { title, robots: { index: false, follow: false } };
}

export default async function AccountPrivacyPage() {
  const requestHeaders = await headers();
  const guard = await requireAuthenticatedAccountShell(requestHeaders, "/account/privacy");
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
            <Alert tone="warning" title="Privacy settings temporarily unavailable">
              We could not verify your session right now. Please refresh in a moment.
            </Alert>
          </Container>
        </Section>
      </PublishedStorefrontShell>
    );
  }

  const [privacyRes, initialCart] = await Promise.all([
    fetchSsrPrivacyRequests(guard, 20),
    resolveSsrCartState({
      headers: requestHeaders,
      resolvedHost: guard.host,
      resolvedPort: guard.port,
      scheme: guard.scheme,
      env: guard.env,
    }),
  ]);

  if (privacyRes.status === "UNAUTHORIZED") {
    redirect(`${buildLoginUrlWithNext("/account/privacy")}&reason=expired`);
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
        activeSection="privacy"
        title="Privacy & data"
        description="Submit DPDP access, export, correction, or erasure requests for your storefront account."
      >
        {privacyRes.status !== "OK" ? (
          <Alert tone="warning" title="Unable to load privacy requests">
            We could not load your privacy request history right now. Please refresh the page.
          </Alert>
        ) : (
          <PrivacyRequestsView initialPage={privacyRes.data} />
        )}
      </AccountShell>
    </PublishedStorefrontShell>
  );
}
