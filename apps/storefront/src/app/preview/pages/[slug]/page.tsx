import type { Metadata } from "next";
import { headers } from "next/headers";
import { PolicyPageView } from "../../../../components/content/PolicyPageView";
import { DraftPreviewBanner } from "../../../../components/preview/DraftPreviewBanner";
import { PreviewErrorView } from "../../../../components/preview/PreviewErrorView";
import { PublishedStorefrontShell } from "../../../../components/PublishedStorefrontShell";
import {
  buildStorefrontFooterData,
  resolveStorefrontBrandName,
} from "../../../../lib/navigation/storefront-navigation";
import {
  extractPreviewTokenFromCookies,
  resolveStorefrontPreview,
} from "../../../../lib/preview/preview-session";
import { adaptContentPageModel } from "../../../../lib/storefront/page-presentation";
import { normalizeContentSlug } from "../../../../lib/storefront/presentation";

export const dynamic = "force-dynamic";

export const metadata: Metadata = {
  title: "Draft page preview",
  robots: { index: false, follow: false },
};

export default async function StorefrontPreviewContentPage({
  params,
}: {
  readonly params: Promise<{ readonly slug: string }>;
}) {
  const [{ slug: rawSlug }, requestHeaders] = await Promise.all([params, headers()]);
  const safeSlug = normalizeContentSlug(rawSlug);
  const token = extractPreviewTokenFromCookies(requestHeaders);
  const result = await resolveStorefrontPreview({ headers: requestHeaders, token });
  if (!result.ok) {
    return <PreviewErrorView title="Draft preview unavailable" message={result.message} />;
  }

  const { snapshot, host } = result;
  if (!safeSlug || !snapshot.targetPage || snapshot.targetPage.slug !== safeSlug) {
    return (
      <PreviewErrorView
        title="Page not included in this preview link"
        message="Signed preview links are bound to a single saved revision. Open preview directly from the desired page in the merchant dashboard."
      />
    );
  }

  const adapted = adaptContentPageModel(snapshot.targetPage, snapshot.config);
  if (!adapted) {
    return (
      <PreviewErrorView
        title="Preview page could not be rendered"
        message="The bound page draft did not pass storefront presentation checks."
      />
    );
  }

  const brand = resolveStorefrontBrandName(snapshot.config);
  const footerData = buildStorefrontFooterData(snapshot.config);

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
        <PolicyPageView page={adapted} publishedPages={footerData.publishedPages} />
      </PublishedStorefrontShell>
    </div>
  );
}
