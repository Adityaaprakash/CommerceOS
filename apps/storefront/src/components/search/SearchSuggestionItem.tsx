"use client";

import { MediaFrame, cn } from "@commerceos/ui";
import type { StorefrontSearchSuggestionModel } from "../../lib/storefront/search";

export interface SearchSuggestionItemProps {
  readonly id: string;
  readonly suggestion: StorefrontSearchSuggestionModel;
  readonly isActive: boolean;
  readonly onSelect: (suggestion: StorefrontSearchSuggestionModel) => void;
  readonly onHover: () => void;
}

export function SearchSuggestionItem({
  id,
  suggestion,
  isActive,
  onSelect,
  onHover,
}: SearchSuggestionItemProps) {
  return (
    <li
      id={id}
      role="option"
      aria-selected={isActive}
      className="list-none"
      data-slot="search-suggestion-item"
    >
      <button
        type="button"
        tabIndex={-1}
        onMouseDown={(event) => {
          // Keep combobox input focus stable through pointer selection so click commits cleanly.
          event.preventDefault();
        }}
        onMouseEnter={onHover}
        onClick={() => onSelect(suggestion)}
        className={cn(
          "flex min-h-14 w-full items-center gap-3 rounded-[4px] px-3 py-2 text-left transition-colors",
          isActive
            ? "bg-surface-subtle text-ink ring-1 ring-inset ring-border-strong"
            : "bg-surface text-ink hover:bg-surface-subtle",
        )}
      >
        <div className="w-10 shrink-0">
          <MediaFrame
            src={suggestion.thumbnail?.src ?? null}
            alt={suggestion.thumbnail?.alt ?? suggestion.title}
            ratio="4/5"
            className="rounded-[4px]"
          />
        </div>

        <div className="min-w-0 flex-1">
          <p className="truncate text-sm font-medium text-ink">{suggestion.title}</p>
          <div className="flex flex-wrap items-center gap-x-2 gap-y-0.5 text-xs text-ink-muted">
            {suggestion.matchedSku ? (
              <span className="truncate">SKU {suggestion.matchedSku}</span>
            ) : null}
            {suggestion.formattedPrice ? (
              <span className="cos-tabular font-medium text-ink">{suggestion.formattedPrice}</span>
            ) : null}
          </div>
        </div>
      </button>
    </li>
  );
}
