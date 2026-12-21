import type { Metadata } from "next";
import Link from "next/link";
import { headers } from "next/headers";
import { notFound } from "next/navigation";
import { PublishedStorefrontShell } from "../../../components/PublishedStorefrontShell";
import { StorefrontServiceErrorView } from "../../../components/StorefrontServiceErrorView";
import { AuthLayout } from "../../../components/auth/AuthLayout";
import { VerifyEmailView } from "../../../components/auth/VerifyEmailView";
import { resolveStorefrontBrandName } from "../../../lib/navigation/storefront-navigation";
import { resolvePageStyleDelivery } from "../../../lib/security/csp";
import { resolveStorefrontBootstrap } from "../../../lib/tenant/bootstrap";
import { resolveStorefrontShellContext } from "../../../lib/storefront/ssr-shell";

export const dynamic = "force-dynamic";

export async function generateMetadata(): Promise<Metadata> {
  const requestHeaders = await headers();
  const bootstrap = await resolveStorefrontBootstrap({ headers: requestHeaders });
  if (bootstrap.status === "UNAVAILABLE") {
    notFound();
  }
  const title =
    bootstrap.status === "PUBLISHED"
      ? `Verify email | ${resolveStorefrontBrandName(bootstrap.config)}`
      : "Verify email";
  return {
    title,
    robots: { index: false, follow: false },
    referrer: "no-referrer",
  };
}

export default async function ShopperVerifyEmailPage({
  searchParams,
}: {
  searchParams: Promise<Record<string, string | string[] | undefined>>;
}) {
  const [requestHeaders, resolvedSearch] = await Promise.all([headers(), searchParams]);
  const shell = await resolveStorefrontShellContext(requestHeaders);
  if (shell.status === "UNAVAILABLE") {
    notFound();
  }
  if (shell.status === "UPSTREAM_ERROR") {
    return <StorefrontServiceErrorView />;
  }

  const brandName = resolveStorefrontBrandName(shell.config);
  const styleDelivery = resolvePageStyleDelivery(requestHeaders);
  const rawToken = resolvedSearch.token;
  const initialToken = typeof rawToken === "string" ? rawToken : null;

  return (
    <PublishedStorefrontShell
      config={shell.config}
      resolvedHost={shell.host}
      session={shell.session}
      cspNonce={styleDelivery.cspNonce}
      themeStylesheetHref={styleDelivery.themeStylesheetHref}
    >
      <AuthLayout
        brandName={brandName}
        title="Verify email"
        description="Confirm your email address so you can sign in securely."
        footer={
          <p className="text-center text-ink-muted">
            <Link
              href="/auth/login"
              prefetch={false}
              className="font-medium text-ink underline-offset-4 hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
            >
              Return to sign in
            </Link>
          </p>
        }
      >
        <VerifyEmailView initialToken={initialToken} />
      </AuthLayout>
    </PublishedStorefrontShell>
  );
}
