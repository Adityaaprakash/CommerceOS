"use client";

import { useId, useState } from "react";
import { Button, FieldError, FieldLabel, Input } from "@commerceos/ui";
import { formatPaiseToMajorInput, parseMajorInrToPaise } from "../../lib/storefront/catalog-price";

export interface ValidatedPriceRange {
  readonly ok: boolean;
  readonly minPaise: number | null;
  readonly maxPaise: number | null;
  readonly error: string | null;
}

function parseOptionalPriceInput(
  raw: string,
):
  | { readonly ok: true; readonly paise: number | null }
  | { readonly ok: false; readonly message: string } {
  if (raw.trim().length === 0) {
    return { ok: true, paise: null };
  }
  return parseMajorInrToPaise(raw);
}

export function validatePriceRangeInputs(rawMin: string, rawMax: string): ValidatedPriceRange {
  const minResult = parseOptionalPriceInput(rawMin);
  if (!minResult.ok) {
    return {
      ok: false,
      minPaise: null,
      maxPaise: null,
      error: `Minimum price: ${minResult.message}`,
    };
  }

  const maxResult = parseOptionalPriceInput(rawMax);
  if (!maxResult.ok) {
    return {
      ok: false,
      minPaise: null,
      maxPaise: null,
      error: `Maximum price: ${maxResult.message}`,
    };
  }

  if (minResult.paise !== null && maxResult.paise !== null && minResult.paise > maxResult.paise) {
    return {
      ok: false,
      minPaise: null,
      maxPaise: null,
      error: "Minimum price cannot exceed maximum price.",
    };
  }

  return {
    ok: true,
    minPaise: minResult.paise,
    maxPaise: maxResult.paise,
    error: null,
  };
}

export interface CatalogPriceFilterImmediateProps {
  readonly mode: "immediate";
  readonly minPricePaise: number | null;
  readonly maxPricePaise: number | null;
  readonly currency?: string;
  readonly disabled?: boolean;
  readonly onApplyPrice: (minPaise: number | null, maxPaise: number | null) => void;
}

export interface CatalogPriceFilterDraftProps {
  readonly mode: "draft";
  readonly minInput: string;
  readonly maxInput: string;
  readonly error: string | null;
  readonly currency?: string;
  readonly disabled?: boolean;
  readonly onDraftChange: (nextMinInput: string, nextMaxInput: string) => void;
}

export type CatalogPriceFilterProps =
  | CatalogPriceFilterImmediateProps
  | CatalogPriceFilterDraftProps;

export function CatalogPriceFilter(props: CatalogPriceFilterProps) {
  if (props.mode === "draft") {
    return <DraftPriceInputs {...props} />;
  }

  // Re-key when committed URL prices change so Reset / chip removal clears stale typed inputs cleanly.
  const externalKey = `${props.minPricePaise ?? ""}:${props.maxPricePaise ?? ""}`;
  return <ImmediatePriceInputs key={externalKey} {...props} />;
}

function ImmediatePriceInputs({
  minPricePaise,
  maxPricePaise,
  currency = "INR",
  disabled = false,
  onApplyPrice,
}: CatalogPriceFilterImmediateProps) {
  const [minInput, setMinInput] = useState(() => formatPaiseToMajorInput(minPricePaise));
  const [maxInput, setMaxInput] = useState(() => formatPaiseToMajorInput(maxPricePaise));
  const [error, setError] = useState<string | null>(null);

  const handleSubmit = (event: React.FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    const validation = validatePriceRangeInputs(minInput, maxInput);
    if (!validation.ok) {
      setError(validation.error);
      return;
    }
    setError(null);
    onApplyPrice(validation.minPaise, validation.maxPaise);
  };

  return (
    <form onSubmit={handleSubmit} className="space-y-3" data-slot="catalog-price-filter" noValidate>
      <PriceFields
        minInput={minInput}
        maxInput={maxInput}
        error={error}
        currency={currency}
        disabled={disabled}
        onMinChange={(value) => {
          setMinInput(value);
          if (error) setError(null);
        }}
        onMaxChange={(value) => {
          setMaxInput(value);
          if (error) setError(null);
        }}
      />
      <Button type="submit" variant="outline" size="sm" disabled={disabled} className="w-full">
        Apply price
      </Button>
    </form>
  );
}

function DraftPriceInputs({
  minInput,
  maxInput,
  error,
  currency = "INR",
  disabled = false,
  onDraftChange,
}: CatalogPriceFilterDraftProps) {
  return (
    <div className="space-y-3" data-slot="catalog-price-filter">
      <PriceFields
        minInput={minInput}
        maxInput={maxInput}
        error={error}
        currency={currency}
        disabled={disabled}
        onMinChange={(value) => onDraftChange(value, maxInput)}
        onMaxChange={(value) => onDraftChange(minInput, value)}
      />
    </div>
  );
}

interface PriceFieldsProps {
  readonly minInput: string;
  readonly maxInput: string;
  readonly error: string | null;
  readonly currency: string;
  readonly disabled: boolean;
  readonly onMinChange: (value: string) => void;
  readonly onMaxChange: (value: string) => void;
}

function PriceFields({
  minInput,
  maxInput,
  error,
  currency,
  disabled,
  onMinChange,
  onMaxChange,
}: PriceFieldsProps) {
  const minId = useId();
  const maxId = useId();

  return (
    <div className="space-y-2.5">
      <div className="grid grid-cols-2 gap-2">
        <div className="flex min-w-0 flex-col gap-1.5">
          <FieldLabel htmlFor={minId} disabled={disabled} className="text-xs text-ink-muted">
            Min ({currency})
          </FieldLabel>
          <Input
            id={minId}
            type="text"
            inputMode="decimal"
            placeholder="0"
            value={minInput}
            invalid={Boolean(error)}
            disabled={disabled}
            onChange={(event) => onMinChange(event.target.value)}
            aria-label={`Minimum price in ${currency}`}
          />
        </div>
        <div className="flex min-w-0 flex-col gap-1.5">
          <FieldLabel htmlFor={maxId} disabled={disabled} className="text-xs text-ink-muted">
            Max ({currency})
          </FieldLabel>
          <Input
            id={maxId}
            type="text"
            inputMode="decimal"
            placeholder="Any"
            value={maxInput}
            invalid={Boolean(error)}
            disabled={disabled}
            onChange={(event) => onMaxChange(event.target.value)}
            aria-label={`Maximum price in ${currency}`}
          />
        </div>
      </div>
      {error ? <FieldError>{error}</FieldError> : null}
    </div>
  );
}
