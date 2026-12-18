import { StorefrontCatalogSkeleton } from "../components/storefront/StorefrontStates";

export default function StorefrontHomeLoading() {
  return (
    <main className="min-h-screen bg-canvas text-ink">
      <StorefrontCatalogSkeleton cards={4} showIntro />
    </main>
  );
}
