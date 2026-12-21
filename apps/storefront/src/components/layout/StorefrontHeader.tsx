import { Suspense } from "react";
import { Search } from "lucide-react";
import { Button, Container } from "@commerceos/ui";
import type { StorefrontNavLink } from "../../lib/navigation/storefront-navigation";
import { StorefrontSearch } from "../search/StorefrontSearch";
import { MobileNavigation } from "./MobileNavigation";
import { PrimaryNavigation } from "./PrimaryNavigation";
import { StorefrontAccountAction } from "./StorefrontAccountAction";
import { StorefrontBrand } from "./StorefrontBrand";
import { StorefrontCartIndicator } from "./StorefrontCartIndicator";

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

        <div className="flex shrink-0 items-center gap-1.5 sm:gap-3">
          <Suspense
            fallback={
              <Button
                type="button"
                variant="ghost"
                size="md"
                aria-label="Open catalog search"
                className="gap-2 px-2.5 sm:px-3"
              >
                <Search className="h-4 w-4 shrink-0" aria-hidden="true" />
                <span className="hidden text-sm font-medium sm:inline">Search</span>
              </Button>
            }
          >
            <StorefrontSearch brandName={brandName} />
          </Suspense>
          <StorefrontAccountAction />
          <StorefrontCartIndicator />
        </div>
      </Container>
    </header>
  );
}
