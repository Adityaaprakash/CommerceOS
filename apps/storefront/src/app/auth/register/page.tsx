import type { Metadata } from "next";
import Link from "next/link";
import { headers } from "next/headers";
import { notFound } from "next/navigation";
import { PublishedStorefrontShell } from "../../../components/PublishedStorefrontShell";
import { StorefrontServiceErrorView } from "../../../components/StorefrontServiceErrorView";
import { AuthLayout } from "../../../components/auth/AuthLayout";
import { RegisterForm } from "../../../components/auth/RegisterForm";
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
      ? `Create account | ${resolveStorefrontBrandName(bootstrap.config)}`
      : "Create account";
  return { title, robots: { index: false, follow: false } };
}

export default async function ShopperRegisterPage() {
  const requestHeaders = await headers();
  const shell = await resolveStorefrontShellContext(requestHeaders);
  if (shell.status === "UNAVAILABLE") {
    notFound();
  }
  if (shell.status === "UPSTREAM_ERROR") {
    return <StorefrontServiceErrorView />;
  }

  const brandName = resolveStorefrontBrandName(shell.config);
  const styleDelivery = resolvePageStyleDelivery(requestHeaders);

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
        title="Create account"
        description="Register with your email to save addresses and manage your shopping account."
        footer={
          <p className="text-center text-ink-muted">
            Already have an account?{" "}
            <Link
              href="/auth/login"
              prefetch={false}
              className="font-medium text-ink underline-offset-4 hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
            >
              Sign in
            </Link>
          </p>
        }
      >
        <RegisterForm />
      </AuthLayout>
    </PublishedStorefrontShell>
  );
}
