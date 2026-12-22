import type { Metadata } from "next";
import { headers } from "next/headers";
import { notFound } from "next/navigation";
import { Breadcrumb, Container, Section } from "@commerceos/ui";
import { PublishedStorefrontShell } from "../../components/PublishedStorefrontShell";
import { StorefrontServiceErrorView } from "../../components/StorefrontServiceErrorView";
import { GuestOrderTrackView } from "../../components/orders/GuestOrderTrackView";
import { resolveSsrCartState } from "../../lib/cart/cart-server";
import { loadServerStorefrontEnv } from "../../lib/config/env.server";
import { resolveStorefrontBrandName } from "../../lib/navigation/storefront-navigation";
import { resolvePageStyleDelivery } from "../../lib/security/csp";
import { resolveStorefrontShellContext } from "../../lib/storefront/ssr-shell";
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
      ? `Track order | ${resolveStorefrontBrandName(bootstrap.config)}`
      : "Track order";
  return { title, robots: { index: false, follow: false } };
}

export default async function TrackOrderPage() {
  const requestHeaders = await headers();
  const shell = await resolveStorefrontShellContext(requestHeaders);
  if (shell.status === "UNAVAILABLE") {
    notFound();
  }
  if (shell.status === "UPSTREAM_ERROR") {
    return <StorefrontServiceErrorView />;
  }

  const initialCart = await resolveSsrCartState({
    headers: requestHeaders,
    resolvedHost: shell.host,
    resolvedPort: shell.port,
    scheme: shell.scheme,
    env: loadServerStorefrontEnv(),
  });

  const brandName = resolveStorefrontBrandName(shell.config);
  const styleDelivery = resolvePageStyleDelivery(requestHeaders);

  return (
    <PublishedStorefrontShell
      config={shell.config}
      resolvedHost={shell.host}
      session={shell.session}
      initialCart={initialCart}
      cspNonce={styleDelivery.cspNonce}
      themeStylesheetHref={styleDelivery.themeStylesheetHref}
    >
      <Section spacing="md">
        <Container className="space-y-6">
          <Breadcrumb items={[{ label: "Home", href: "/" }, { label: "Track order" }]} />
          <GuestOrderTrackView brandName={brandName} />
        </Container>
      </Section>
    </PublishedStorefrontShell>
  );
}
