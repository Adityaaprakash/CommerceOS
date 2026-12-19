"use client";

import { useTransition } from "react";
import { useRouter } from "next/navigation";
import {
  applyCatalogFilterPatch,
  type CatalogFacetModel,
  buildActiveFilterChips,
} from "../../lib/storefront/catalog-filters";
import type { CatalogDiscoveryState, CatalogSortMode } from "../../lib/storefront/catalog-state";
import { buildCatalogHref } from "../../lib/storefront/catalog-url";
import { ActiveFilterChips } from "./ActiveFilterChips";
import { CatalogFilterPanel } from "./CatalogFilterPanel";
import { CatalogSortControl } from "./CatalogSortControl";
import { MobileFilterDrawer } from "./MobileFilterDrawer";

export interface CatalogDiscoveryShellProps {
  readonly basePath: string;
  readonly state: CatalogDiscoveryState;
  readonly facets: CatalogFacetModel;
  readonly lockedCollectionSlug?: string;
  readonly resultSummary?: string;
  readonly children: React.ReactNode;
}

export function CatalogDiscoveryShell({
  basePath,
  state,
  facets,
  lockedCollectionSlug,
  resultSummary,
  children,
}: CatalogDiscoveryShellProps) {
  const router = useRouter();
  const [isPending, startTransition] = useTransition();

  const navigateWithState = (nextState: CatalogDiscoveryState) => {
    const nextHref = buildCatalogHref(basePath, nextState, {
      lockedCollectionSlug,
    });
    startTransition(() => {
      router.push(nextHref, { scroll: false });
    });
  };

  const handleSortChange = (nextSort: CatalogSortMode) => {
    navigateWithState(applyCatalogFilterPatch(state, { sort: nextSort }));
  };

  const activeFilterCount = buildActiveFilterChips(state, facets, {
    lockedCollectionSlug,
  }).length;

  return (
    <div
      className="space-y-6"
      data-slot="catalog-discovery-shell"
      data-pending={isPending ? "true" : "false"}
    >
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-border pb-4">
        <div className="flex min-w-0 items-center gap-3">
          <MobileFilterDrawer
            state={state}
            facets={facets}
            lockedCollectionSlug={lockedCollectionSlug}
            disabled={isPending}
            onApplyState={navigateWithState}
          />
          <p className="text-sm text-ink-muted" aria-live="polite">
            {isPending
              ? "Updating results…"
              : (resultSummary ??
                (activeFilterCount > 0
                  ? `${activeFilterCount} active filter${activeFilterCount === 1 ? "" : "s"}`
                  : "Browse published catalog"))}
          </p>
        </div>

        <CatalogSortControl
          value={state.sort}
          hasSearchQuery={Boolean(state.q)}
          disabled={isPending}
          onSortChange={handleSortChange}
        />
      </div>

      <ActiveFilterChips
        state={state}
        facets={facets}
        lockedCollectionSlug={lockedCollectionSlug}
        disabled={isPending}
        onStateChange={navigateWithState}
      />

      <div className="grid grid-cols-1 gap-8 lg:grid-cols-[260px_minmax(0,1fr)] lg:items-start">
        <aside
          aria-label="Catalog filters"
          className="hidden rounded-[4px] border border-border bg-surface p-5 lg:sticky lg:top-20 lg:block"
          data-slot="catalog-desktop-sidebar"
        >
          <CatalogFilterPanel
            mode="immediate"
            state={state}
            facets={facets}
            lockedCollectionSlug={lockedCollectionSlug}
            disabled={isPending}
            onStateChange={navigateWithState}
          />
        </aside>

        <div
          aria-busy={isPending}
          className={isPending ? "min-w-0 opacity-70 motion-safe:transition-opacity" : "min-w-0"}
          data-slot="catalog-results-region"
        >
          {children}
        </div>
      </div>
    </div>
  );
}
