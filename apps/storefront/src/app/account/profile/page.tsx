import type { Metadata } from "next";
import { headers } from "next/headers";
import { notFound, redirect } from "next/navigation";
import { Alert, Container, Section } from "@commerceos/ui";
import { PublishedStorefrontShell } from "../../../components/PublishedStorefrontShell";
import { StorefrontServiceErrorView } from "../../../components/StorefrontServiceErrorView";
import { AccountShell } from "../../../components/account/AccountShell";
import { ProfileForm } from "../../../components/account/ProfileForm";
import {
  fetchSsrAccountProfile,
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
      ? `Profile | ${resolveStorefrontBrandName(bootstrap.config)}`
      : "Profile";
  return { title, robots: { index: false, follow: false } };
}

export default async function AccountProfilePage() {
  const requestHeaders = await headers();
  const guard = await requireAuthenticatedAccountShell(requestHeaders, "/account/profile");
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
            <Alert tone="warning" title="Profile temporarily unavailable">
              We could not verify your session right now. Please refresh in a moment.
            </Alert>
          </Container>
        </Section>
      </PublishedStorefrontShell>
    );
  }

  const [profileRes, initialCart] = await Promise.all([
    fetchSsrAccountProfile(guard),
    resolveSsrCartState({
      headers: requestHeaders,
      resolvedHost: guard.host,
      resolvedPort: guard.port,
      scheme: guard.scheme,
      env: guard.env,
    }),
  ]);

  if (profileRes.status === "UNAUTHORIZED") {
    redirect(`${buildLoginUrlWithNext("/account/profile")}&reason=expired`);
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
        activeSection="profile"
        title="Profile"
        description="Update your display name, mobile number, and promotional communication preference."
      >
        {profileRes.status !== "OK" ? (
          <Alert tone="warning" title="Unable to load profile">
            We could not load your profile right now. Please refresh the page.
          </Alert>
        ) : (
          <ProfileForm initialProfile={profileRes.data} />
        )}
      </AccountShell>
    </PublishedStorefrontShell>
  );
}
