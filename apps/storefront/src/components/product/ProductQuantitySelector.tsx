"use client";

import * as React from "react";
import { Minus, Plus } from "lucide-react";
import { Button, Input } from "@commerceos/ui";
import {
  MAX_ITEM_QUANTITY,
  MIN_ITEM_QUANTITY,
  validateItemQuantity,
} from "../../lib/storefront/purchase-readiness";

export interface ProductQuantitySelectorProps {
  readonly value: number;
  readonly rawText: string;
  readonly error: string | null;
  readonly disabled?: boolean;
  readonly onChangeRaw: (nextRaw: string) => void;
  readonly onStep: (nextValue: number) => void;
}

export function ProductQuantitySelector({
  value,
  rawText,
  error,
  disabled = false,
  onChangeRaw,
  onStep,
}: ProductQuantitySelectorProps) {
  const inputId = React.useId();
  const errorId = `${inputId}-error`;
  const parsed = validateItemQuantity(rawText);
  const effectiveQty = parsed.valid && parsed.value !== null ? parsed.value : value;

  return (
    <div data-slot="product-quantity-selector" className="space-y-1.5">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <label htmlFor={inputId} className="text-sm font-medium text-ink">
          Quantity
        </label>
        <span className="text-xs text-ink-subtle">
          Min {MIN_ITEM_QUANTITY} · Max {MAX_ITEM_QUANTITY} per line
        </span>
      </div>

      <div className="inline-flex items-center gap-1.5">
        <Button
          type="button"
          variant="outline"
          size="sm"
          disabled={disabled || effectiveQty <= MIN_ITEM_QUANTITY}
          aria-label="Decrease quantity"
          data-slot="quantity-decrement"
          onClick={() => onStep(Math.max(MIN_ITEM_QUANTITY, effectiveQty - 1))}
          className="min-h-[44px] min-w-[44px] px-0"
        >
          <Minus className="h-4 w-4" aria-hidden="true" />
        </Button>

        <Input
          id={inputId}
          type="text"
          inputMode="numeric"
          autoComplete="off"
          value={rawText}
          disabled={disabled}
          invalid={Boolean(error)}
          aria-describedby={error ? errorId : undefined}
          data-slot="quantity-input"
          onChange={(event) => onChangeRaw(event.target.value)}
          className="w-16 min-h-[44px] text-center font-medium cos-tabular"
        />

        <Button
          type="button"
          variant="outline"
          size="sm"
          disabled={disabled || effectiveQty >= MAX_ITEM_QUANTITY}
          aria-label="Increase quantity"
          data-slot="quantity-increment"
          onClick={() => onStep(Math.min(MAX_ITEM_QUANTITY, effectiveQty + 1))}
          className="min-h-[44px] min-w-[44px] px-0"
        >
          <Plus className="h-4 w-4" aria-hidden="true" />
        </Button>
      </div>

      {error ? (
        <p id={errorId} role="alert" className="text-xs font-medium text-danger">
          {error}
        </p>
      ) : null}
    </div>
  );
}
