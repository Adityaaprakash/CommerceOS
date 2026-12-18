import { Container } from "@commerceos/ui";
import type { StorefrontNavLink } from "../../lib/navigation/storefront-navigation";
import { MobileNavigation } from "./MobileNavigation";
import { PrimaryNavigation } from "./PrimaryNavigation";
import { StorefrontAccountAction } from "./StorefrontAccountAction";
import { StorefrontBrand } from "./StorefrontBrand";

export interface StorefrontHeaderProps {
  readonly brandName: string;
  readonly logoUrl?: string | null;
  readonly navigationItems: readonly StorefrontNavLink[];
  readonly publishedPages: readonly StorefrontNavLink[];
}

export function StorefrontHeader({
  brandName,
  logoUrl,
  navigationItems,
  publishedPages,
}: StorefrontHeaderProps) {
  return (
    <header className="sticky top-0 z-20 border-b border-border bg-surface">
      <Container className="flex h-16 items-center justify-between gap-3">
        <div className="flex min-w-0 items-center gap-2 md:gap-8">
          <MobileNavigation
            brandName={brandName}
            items={navigationItems}
            publishedPages={publishedPages}
          />
          <StorefrontBrand brandName={brandName} logoUrl={logoUrl} />
          <PrimaryNavigation items={navigationItems} />
        </div>

        <div className="flex shrink-0 items-center gap-2 sm:gap-3">
          <StorefrontAccountAction />
        </div>
      </Container>
    </header>
  );
}
