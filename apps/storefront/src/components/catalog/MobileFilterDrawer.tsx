"use client";

import { useState } from "react";
import { SlidersHorizontal } from "lucide-react";
import { Badge, Button, Drawer } from "@commerceos/ui";
import {
  type CatalogFacetModel,
  buildActiveFilterChips,
  clearAllCatalogFilters,
} from "../../lib/storefront/catalog-filters";
import { formatPaiseToMajorInput } from "../../lib/storefront/catalog-price";
import type { CatalogDiscoveryState } from "../../lib/storefront/catalog-state";
import { CatalogFilterPanel } from "./CatalogFilterPanel";
import { validatePriceRangeInputs } from "./CatalogPriceFilter";

export interface MobileFilterDrawerProps {
  readonly state: CatalogDiscoveryState;
  readonly facets: CatalogFacetModel;
  readonly lockedCollectionSlug?: string;
  readonly disabled?: boolean;
  readonly onApplyState: (nextState: CatalogDiscoveryState) => void;
}

export function MobileFilterDrawer({
  state,
  facets,
  lockedCollectionSlug,
  disabled = false,
  onApplyState,
}: MobileFilterDrawerProps) {
  const [open, setOpen] = useState(false);
  const [draftState, setDraftState] = useState<CatalogDiscoveryState>(state);
  const [minPriceInput, setMinPriceInput] = useState(() =>
    formatPaiseToMajorInput(state.minPricePaise),
  );
  const [maxPriceInput, setMaxPriceInput] = useState(() =>
    formatPaiseToMajorInput(state.maxPricePaise),
  );
  const [priceError, setPriceError] = useState<string | null>(null);

  const activeCount = buildActiveFilterChips(state, facets, {
    lockedCollectionSlug,
  }).length;

  const openDrawer = () => {
    setDraftState(state);
    setMinPriceInput(formatPaiseToMajorInput(state.minPricePaise));
    setMaxPriceInput(formatPaiseToMajorInput(state.maxPricePaise));
    setPriceError(null);
    setOpen(true);
  };

  const handleClose = () => {
    setPriceError(null);
    setOpen(false);
  };

  const handleResetDraft = () => {
    setDraftState(clearAllCatalogFilters(draftState, { lockedCollectionSlug }));
    setMinPriceInput("");
    setMaxPriceInput("");
    setPriceError(null);
  };

  const handleApply = () => {
    const validation = validatePriceRangeInputs(minPriceInput, maxPriceInput);
    if (!validation.ok) {
      setPriceError(validation.error);
      return;
    }

    const committed: CatalogDiscoveryState = {
      ...draftState,
      collection: lockedCollectionSlug ?? draftState.collection,
      minPricePaise: validation.minPaise,
      maxPricePaise: validation.maxPaise,
      cursor: null,
    };

    setPriceError(null);
    setOpen(false);
    onApplyState(committed);
  };

  return (
    <>
      <Button
        type="button"
        variant="outline"
        size="md"
        disabled={disabled}
        aria-expanded={open}
        onClick={openDrawer}
        data-slot="mobile-filter-trigger"
        className="lg:hidden"
      >
        <SlidersHorizontal className="h-4 w-4 shrink-0" aria-hidden="true" />
        <span>Filters</span>
        {activeCount > 0 ? (
          <Badge tone="neutral" className="ml-0.5 border-border-strong bg-surface text-ink">
            {activeCount}
          </Badge>
        ) : null}
      </Button>

      <Drawer
        open={open}
        onClose={handleClose}
        side="left"
        title="Filters"
        description="Refine published items without losing your place."
        closeLabel="Close filters"
        footer={
          <div className="flex w-full flex-wrap items-center justify-between gap-2">
            <Button type="button" variant="ghost" size="sm" onClick={handleResetDraft}>
              Reset all
            </Button>
            <div className="flex items-center gap-2">
              <Button type="button" variant="outline" size="md" onClick={handleClose}>
                Cancel
              </Button>
              <Button type="button" variant="primary" size="md" onClick={handleApply}>
                Apply filters
              </Button>
            </div>
          </div>
        }
      >
        <CatalogFilterPanel
          mode="draft"
          state={draftState}
          facets={facets}
          lockedCollectionSlug={lockedCollectionSlug}
          minPriceInput={minPriceInput}
          maxPriceInput={maxPriceInput}
          priceError={priceError}
          onDraftPriceChange={(nextMin, nextMax) => {
            setMinPriceInput(nextMin);
            setMaxPriceInput(nextMax);
            if (priceError) setPriceError(null);
          }}
          onStateChange={(nextDraft) => setDraftState(nextDraft)}
        />
      </Drawer>
    </>
  );
}
