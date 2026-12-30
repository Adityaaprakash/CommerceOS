import type { Metadata } from "next";
import { headers } from "next/headers";
import { StorefrontHome } from "../../components/home/StorefrontHome";
import { DraftPreviewBanner } from "../../components/preview/DraftPreviewBanner";
import { PreviewErrorView } from "../../components/preview/PreviewErrorView";
import { PublishedStorefrontShell } from "../../components/PublishedStorefrontShell";
import {
  extractPreviewTokenFromCookies,
  resolveStorefrontPreview,
} from "../../lib/preview/preview-session";
import {
  adaptCollectionCard,
  adaptPageSections,
  adaptProductCard,
  resolveFallbackHeroFromConfig,
} from "../../lib/storefront/presentation";
import type { StorefrontHomePageModel } from "../../lib/storefront/content-types";
import { resolveStorefrontBrandName } from "../../lib/navigation/storefront-navigation";

export const dynamic = "force-dynamic";

export const metadata: Metadata = {
  title: "Draft preview",
  robots: { index: false, follow: false },
};

export default async function StorefrontPreviewHomePage({
  searchParams,
}: {
  readonly searchParams?: Promise<{ status?: string }>;
}) {
  const [requestHeaders, query] = await Promise.all([
    headers(),
    searchParams ?? Promise.resolve<{ status?: string }>({}),
  ]);
  if (query.status === "exited") {
    return (
      <PreviewErrorView
        title="Draft preview ended"
        message="Your private preview cookie has been cleared. Public visitors continue to see only published content."
      />
    );
  }

  const token = extractPreviewTokenFromCookies(requestHeaders);
  const result = await resolveStorefrontPreview({ headers: requestHeaders, token });
  if (!result.ok) {
    return <PreviewErrorView title="Draft preview unavailable" message={result.message} />;
  }

  const { snapshot, host } = result;
  const brand = resolveStorefrontBrandName(snapshot.config);
  const collections = (snapshot.featuredCollections ?? [])
    .map((item) => adaptCollectionCard(item))
    .filter((item): item is NonNullable<typeof item> => item !== null);
  const products = (snapshot.featuredProducts ?? [])
    .map((item) => adaptProductCard(item))
    .filter((item): item is NonNullable<typeof item> => item !== null);
  const sections = snapshot.homePage
    ? adaptPageSections(snapshot.homePage)
    : [resolveFallbackHeroFromConfig(snapshot.config)];
  const model: StorefrontHomePageModel = {
    pageTitle: snapshot.homePage?.title ?? brand,
    seoTitle: snapshot.homePage?.seo?.title ?? null,
    seoDescription: snapshot.homePage?.seo?.description ?? null,
    sections,
    featuredCollections: collections,
    featuredProducts: products,
  };

  return (
    <div className="flex min-h-screen flex-col">
      <DraftPreviewBanner
        brandName={brand}
        themeKind={snapshot.themeKind}
        themeRevision={snapshot.themeRevision}
        pageKind={snapshot.pageKind}
        pageSlug={snapshot.pageSlug}
        expiresAt={snapshot.expiresAt}
        storefrontPublished={snapshot.storefrontPublished}
      />
      <PublishedStorefrontShell
        config={snapshot.config}
        resolvedHost={host}
        session={{ status: "ANONYMOUS" }}
        themeStylesheetHref="/preview/theme.css"
      >
        <StorefrontHome config={snapshot.config} model={model} />
      </PublishedStorefrontShell>
    </div>
  );
}
