"use client";

import * as React from "react";
import { Minus, Plus } from "lucide-react";
import { Button } from "@commerceos/ui";
import {
  MAX_ITEM_QUANTITY,
  MIN_ITEM_QUANTITY,
  validateItemQuantity,
} from "../../lib/storefront/purchase-readiness";

export interface CartQuantityControlProps {
  readonly itemId: string;
  readonly productTitle: string;
  readonly quantity: number;
  readonly available: boolean;
  readonly availableQuantity: number;
  readonly pending?: boolean;
  readonly disabled?: boolean;
  readonly onUpdateQuantity: (nextQuantity: number) => void;
}

export function CartQuantityControl({
  itemId,
  productTitle,
  quantity,
  available,
  availableQuantity,
  pending = false,
  disabled = false,
  onUpdateQuantity,
}: CartQuantityControlProps): React.JSX.Element {
  const [editingText, setEditingText] = React.useState<string | null>(null);
  const inputText = editingText !== null ? editingText : String(quantity);

  const [localError, setLocalError] = React.useState<string | null>(null);
  const inputId = React.useId();

  const maxAllowed =
    available && availableQuantity > 0
      ? Math.min(MAX_ITEM_QUANTITY, Math.max(availableQuantity, quantity))
      : MAX_ITEM_QUANTITY;

  const commitValue = React.useCallback(
    (rawText: string) => {
      const check = validateItemQuantity(rawText);
      if (!check.valid || check.value === null) {
        setLocalError(check.error ?? "Invalid quantity.");
        setEditingText(null);
        return;
      }
      setLocalError(null);
      setEditingText(null);
      if (check.value === quantity) {
        return;
      }
      onUpdateQuantity(check.value);
    },
    [quantity, onUpdateQuantity],
  );

  const canDecrement = !disabled && !pending && quantity > MIN_ITEM_QUANTITY;
  const canIncrement = !disabled && !pending && quantity < maxAllowed;

  return (
    <div className="space-y-1" data-slot="cart-quantity-control" data-item-id={itemId}>
      <div className="inline-flex items-center rounded-[6px] border border-border bg-surface">
        <Button
          type="button"
          variant="ghost"
          size="sm"
          disabled={!canDecrement}
          aria-label={`Decrease quantity for ${productTitle}`}
          onClick={() => {
            setLocalError(null);
            onUpdateQuantity(Math.max(MIN_ITEM_QUANTITY, quantity - 1));
          }}
          className="min-h-11 min-w-11 rounded-r-none px-0"
        >
          <Minus className="h-3.5 w-3.5" aria-hidden="true" />
        </Button>

        <label htmlFor={inputId} className="sr-only">
          Quantity for {productTitle}
        </label>
        <input
          id={inputId}
          type="text"
          inputMode="numeric"
          pattern="[0-9]*"
          value={inputText}
          disabled={disabled || pending}
          aria-invalid={localError ? "true" : undefined}
          onChange={(e) => {
            setLocalError(null);
            setEditingText(e.target.value);
          }}
          onBlur={() => {
            if (editingText !== null) {
              commitValue(editingText);
            }
          }}
          onKeyDown={(e) => {
            if (e.key === "Enter") {
              e.preventDefault();
              commitValue(inputText);
            } else if (e.key === "Escape") {
              setLocalError(null);
              setEditingText(null);
            }
          }}
          className="cos-tabular min-h-11 w-12 border-x border-border bg-transparent px-1 text-center text-sm font-medium text-ink focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus disabled:text-disabled-ink"
        />

        <Button
          type="button"
          variant="ghost"
          size="sm"
          disabled={!canIncrement}
          aria-label={`Increase quantity for ${productTitle}`}
          onClick={() => {
            setLocalError(null);
            onUpdateQuantity(Math.min(MAX_ITEM_QUANTITY, quantity + 1));
          }}
          className="min-h-11 min-w-11 rounded-l-none px-0"
        >
          <Plus className="h-3.5 w-3.5" aria-hidden="true" />
        </Button>
      </div>

      {localError ? (
        <p role="alert" className="text-xs text-danger">
          {localError}
        </p>
      ) : null}
    </div>
  );
}
