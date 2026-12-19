"use client";

import { X } from "lucide-react";
import {
  type CatalogActiveFilterChip,
  type CatalogFacetModel,
  buildActiveFilterChips,
  clearAllCatalogFilters,
  removeCatalogFilterChip,
} from "../../lib/storefront/catalog-filters";
import type { CatalogDiscoveryState } from "../../lib/storefront/catalog-state";

export interface ActiveFilterChipsProps {
  readonly state: CatalogDiscoveryState;
  readonly facets: CatalogFacetModel;
  readonly lockedCollectionSlug?: string;
  readonly disabled?: boolean;
  readonly onStateChange: (nextState: CatalogDiscoveryState) => void;
}

export function ActiveFilterChips({
  state,
  facets,
  lockedCollectionSlug,
  disabled = false,
  onStateChange,
}: ActiveFilterChipsProps) {
  const chips = buildActiveFilterChips(state, facets, { lockedCollectionSlug });

  if (chips.length === 0) {
    return null;
  }

  return (
    <div
      className="flex flex-wrap items-center gap-2"
      role="region"
      aria-label="Active catalog filters"
      data-slot="active-filter-chips"
    >
      {chips.map((chip: CatalogActiveFilterChip) => (
        <button
          key={chip.key}
          type="button"
          disabled={disabled}
          onClick={() => onStateChange(removeCatalogFilterChip(state, chip))}
          aria-label={`Remove filter: ${chip.label}`}
          className="inline-flex min-h-9 max-w-full items-center gap-1.5 rounded-[4px] border border-border-strong bg-surface-subtle px-3 py-1.5 text-xs font-medium text-ink transition-colors hover:border-border-hover hover:bg-surface focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus disabled:cursor-not-allowed disabled:opacity-50"
        >
          <span className="truncate">{chip.label}</span>
          <X className="h-3.5 w-3.5 shrink-0 text-ink-muted" aria-hidden="true" />
        </button>
      ))}

      <button
        type="button"
        disabled={disabled}
        onClick={() => onStateChange(clearAllCatalogFilters(state, { lockedCollectionSlug }))}
        className="inline-flex min-h-9 items-center px-2.5 py-1.5 text-xs font-medium text-ink underline underline-offset-4 hover:text-accent-ink focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus disabled:cursor-not-allowed disabled:opacity-50"
      >
        Clear all
      </button>
    </div>
  );
}
