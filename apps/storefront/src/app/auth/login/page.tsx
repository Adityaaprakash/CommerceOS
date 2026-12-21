import type { Metadata } from "next";
import Link from "next/link";
import { headers } from "next/headers";
import { notFound } from "next/navigation";
import { PublishedStorefrontShell } from "../../../components/PublishedStorefrontShell";
import { StorefrontServiceErrorView } from "../../../components/StorefrontServiceErrorView";
import { AuthLayout } from "../../../components/auth/AuthLayout";
import { LoginForm } from "../../../components/auth/LoginForm";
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
      ? `Sign in | ${resolveStorefrontBrandName(bootstrap.config)}`
      : "Sign in";
  return { title, robots: { index: false, follow: false } };
}

export default async function ShopperLoginPage({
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
  const rawNext = resolvedSearch.next;
  const nextPath = typeof rawNext === "string" ? rawNext : null;
  const rawReason = resolvedSearch.reason;
  const sessionExpiredNotice = rawReason === "expired";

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
        title="Sign in"
        description="Access your storefront account with your email and password."
        footer={
          <p className="text-center text-ink-muted">
            New to {brandName}?{" "}
            <Link
              href="/auth/register"
              prefetch={false}
              className="font-medium text-ink underline-offset-4 hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
            >
              Create an account
            </Link>
          </p>
        }
      >
        <LoginForm nextPath={nextPath} sessionExpiredNotice={sessionExpiredNotice} />
      </AuthLayout>
    </PublishedStorefrontShell>
  );
}
