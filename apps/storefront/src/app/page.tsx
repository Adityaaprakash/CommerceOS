import type { Metadata } from "next";
import { headers } from "next/headers";
import { notFound } from "next/navigation";
import { PublishedStorefrontShell } from "../components/PublishedStorefrontShell";
import { StorefrontServiceErrorView } from "../components/StorefrontServiceErrorView";
import { resolveStorefrontBootstrap } from "../lib/tenant/bootstrap";

export const dynamic = "force-dynamic";

export async function generateMetadata(): Promise<Metadata> {
  const requestHeaders = await headers();
  const bootstrap = await resolveStorefrontBootstrap({ headers: requestHeaders });

  if (bootstrap.status === "PUBLISHED") {
    const brand = bootstrap.config.merchant?.displayName?.trim() || "Storefront";
    return {
      title: brand,
      description: `${brand} storefront`,
      robots: {
        index: false,
        follow: false,
      },
    };
  }

  return {
    title: "Storefront Unavailable",
    robots: {
      index: false,
      follow: false,
    },
  };
}

export default async function StorefrontHomePage() {
  const requestHeaders = await headers();
  const bootstrap = await resolveStorefrontBootstrap({ headers: requestHeaders });

  if (bootstrap.status === "UNAVAILABLE") {
    notFound();
  }

  if (bootstrap.status === "UPSTREAM_ERROR") {
    return <StorefrontServiceErrorView />;
  }

  return <PublishedStorefrontShell config={bootstrap.config} resolvedHost={bootstrap.host} />;
}
