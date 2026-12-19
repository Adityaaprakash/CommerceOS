"use client";

import { useId } from "react";
import { Checkbox, Divider, Radio, RadioGroup, Text } from "@commerceos/ui";
import {
  applyCatalogFilterPatch,
  type CatalogFacetModel,
  clearAllCatalogFilters,
  toggleAttributeFilterValue,
} from "../../lib/storefront/catalog-filters";
import type { CatalogDiscoveryState } from "../../lib/storefront/catalog-state";
import { CatalogPriceFilter } from "./CatalogPriceFilter";

export interface CatalogFilterPanelCommonProps {
  readonly state: CatalogDiscoveryState;
  readonly facets: CatalogFacetModel;
  readonly lockedCollectionSlug?: string;
  readonly disabled?: boolean;
  readonly onStateChange: (nextState: CatalogDiscoveryState) => void;
}

export type CatalogFilterPanelProps =
  | (CatalogFilterPanelCommonProps & {
      readonly mode: "immediate";
    })
  | (CatalogFilterPanelCommonProps & {
      readonly mode: "draft";
      readonly minPriceInput: string;
      readonly maxPriceInput: string;
      readonly priceError: string | null;
      readonly onDraftPriceChange: (nextMin: string, nextMax: string) => void;
    });

export function CatalogFilterPanel(props: CatalogFilterPanelProps) {
  const { state, facets, lockedCollectionSlug, disabled = false, onStateChange } = props;
  const scopeId = useId();
  const showCollections = !lockedCollectionSlug && facets.collections.length > 0;
  const showCategories = facets.categories.length > 0;
  const hasAnyFiltersApplied = Boolean(
    (!lockedCollectionSlug && state.collection) ||
    state.category ||
    state.attrs.length > 0 ||
    state.minPricePaise !== null ||
    state.maxPricePaise !== null,
  );

  const isAttributeSelected = (attrCode: string, valueCode: string): boolean => {
    const selection = state.attrs.find((entry) => entry.code === attrCode);
    return selection ? selection.values.includes(valueCode) : false;
  };

  return (
    <div className="space-y-6" data-slot="catalog-filter-panel">
      {props.mode === "immediate" && hasAnyFiltersApplied ? (
        <div className="flex items-center justify-between border-b border-border pb-3">
          <Text variant="caption" className="text-ink-muted">
            Filters active
          </Text>
          <button
            type="button"
            disabled={disabled}
            onClick={() => onStateChange(clearAllCatalogFilters(state, { lockedCollectionSlug }))}
            className="text-xs font-medium text-ink underline underline-offset-4 hover:text-accent-ink focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus disabled:opacity-50"
          >
            Clear all
          </button>
        </div>
      ) : null}

      {showCollections ? (
        <div className="space-y-2">
          <RadioGroup legend="Collections">
            <Radio
              name={`${scopeId}-collection`}
              value=""
              label="All collections"
              checked={!state.collection}
              disabled={disabled}
              onChange={() => onStateChange(applyCatalogFilterPatch(state, { collection: null }))}
            />
            {facets.collections.map((collection) => (
              <Radio
                key={collection.code}
                name={`${scopeId}-collection`}
                value={collection.code}
                label={collection.label}
                checked={state.collection === collection.code}
                disabled={disabled}
                onChange={() =>
                  onStateChange(applyCatalogFilterPatch(state, { collection: collection.code }))
                }
              />
            ))}
          </RadioGroup>
          <Divider className="mt-4" />
        </div>
      ) : null}

      {showCategories ? (
        <div className="space-y-2">
          <RadioGroup legend="Categories">
            <Radio
              name={`${scopeId}-category`}
              value=""
              label="All categories"
              checked={!state.category}
              disabled={disabled}
              onChange={() => onStateChange(applyCatalogFilterPatch(state, { category: null }))}
            />
            {facets.categories.map((category) => (
              <Radio
                key={category.code}
                name={`${scopeId}-category`}
                value={category.code}
                label={category.label}
                checked={state.category === category.code}
                disabled={disabled}
                onChange={() =>
                  onStateChange(applyCatalogFilterPatch(state, { category: category.code }))
                }
              />
            ))}
          </RadioGroup>
          <Divider className="mt-4" />
        </div>
      ) : null}

      {facets.attributes.map((attribute) => (
        <div key={attribute.code} className="space-y-2">
          <fieldset className="min-w-0 border-0 p-0">
            <legend className="text-sm font-medium text-ink">{attribute.label}</legend>
            <div className="mt-1 flex flex-col gap-0.5">
              {attribute.options.map((option) => (
                <Checkbox
                  key={`${attribute.code}:${option.code}`}
                  name={`${scopeId}-attr-${attribute.code}`}
                  value={option.code}
                  label={option.label}
                  checked={isAttributeSelected(attribute.code, option.code)}
                  disabled={disabled}
                  onChange={() =>
                    onStateChange(toggleAttributeFilterValue(state, attribute.code, option.code))
                  }
                />
              ))}
            </div>
          </fieldset>
          <Divider className="mt-4" />
        </div>
      ))}

      <fieldset className="min-w-0 border-0 p-0 space-y-3">
        <legend className="text-sm font-medium text-ink">Price range ({facets.currency})</legend>
        {props.mode === "immediate" ? (
          <CatalogPriceFilter
            mode="immediate"
            minPricePaise={state.minPricePaise}
            maxPricePaise={state.maxPricePaise}
            currency={facets.currency}
            disabled={disabled}
            onApplyPrice={(minPaise, maxPaise) =>
              onStateChange(
                applyCatalogFilterPatch(state, {
                  minPricePaise: minPaise,
                  maxPricePaise: maxPaise,
                }),
              )
            }
          />
        ) : (
          <CatalogPriceFilter
            mode="draft"
            minInput={props.minPriceInput}
            maxInput={props.maxPriceInput}
            error={props.priceError}
            currency={facets.currency}
            disabled={disabled}
            onDraftChange={props.onDraftPriceChange}
          />
        )}
      </fieldset>
    </div>
  );
}
