"use client";

import { useId } from "react";
import { Select } from "@commerceos/ui";
import { type CatalogSortMode, getAvailableSortOptions } from "../../lib/storefront/catalog-state";

export interface CatalogSortControlProps {
  readonly value: CatalogSortMode;
  readonly hasSearchQuery: boolean;
  readonly disabled?: boolean;
  readonly onSortChange: (nextSort: CatalogSortMode) => void;
}

export function CatalogSortControl({
  value,
  hasSearchQuery,
  disabled = false,
  onSortChange,
}: CatalogSortControlProps) {
  const selectId = useId();
  const options = getAvailableSortOptions(hasSearchQuery);
  const effectiveValue = options.some((option) => option.value === value)
    ? value
    : (options[0]?.value ?? "NEWEST");

  return (
    <div className="flex min-w-0 items-center gap-2.5" data-slot="catalog-sort-control">
      <label
        htmlFor={selectId}
        className="shrink-0 text-xs font-medium uppercase tracking-wider text-ink-muted"
      >
        Sort
      </label>
      <Select
        id={selectId}
        aria-label="Sort products"
        value={effectiveValue}
        disabled={disabled}
        onChange={(event) => onSortChange(event.target.value as CatalogSortMode)}
        className="min-w-[11.5rem] w-auto"
      >
        {options.map((option) => (
          <option key={option.value} value={option.value}>
            {option.label}
          </option>
        ))}
      </Select>
    </div>
  );
}
