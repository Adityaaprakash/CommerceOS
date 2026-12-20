"use client";

import * as React from "react";
import { Alert, Button, cn } from "@commerceos/ui";
import type { VariantResolutionState } from "../../lib/storefront/variant-selection";

export interface ProductVariantSelectorProps {
  readonly resolution: VariantResolutionState;
  readonly onSelectOption: (attributeId: string, attributeValueId: string) => void;
  readonly onClearSelections: () => void;
}

export function ProductVariantSelector({
  resolution,
  onSelectOption,
  onClearSelections,
}: ProductVariantSelectorProps) {
  const { axisStates, selectedOptions, status, missingAxes, resolvedVariant } = resolution;

  if (axisStates.length === 0) {
    return null;
  }

  const hasSelections = Object.keys(selectedOptions).length > 0;
  const allowClear = hasSelections && !resolution.isSingleVariantAutoResolved;

  const handleGroupKeyDown = (event: React.KeyboardEvent<HTMLDivElement>, optionsCount: number) => {
    if (optionsCount <= 1) {
      return;
    }
    const buttons = Array.from(
      event.currentTarget.querySelectorAll<HTMLButtonElement>('button[role="radio"]'),
    );
    const currentIndex = buttons.findIndex((btn) => btn === document.activeElement);
    if (currentIndex < 0) {
      return;
    }

    let nextIndex = -1;
    if (event.key === "ArrowRight" || event.key === "ArrowDown") {
      nextIndex = (currentIndex + 1) % buttons.length;
    } else if (event.key === "ArrowLeft" || event.key === "ArrowUp") {
      nextIndex = (currentIndex - 1 + buttons.length) % buttons.length;
    } else if (event.key === "Home") {
      nextIndex = 0;
    } else if (event.key === "End") {
      nextIndex = buttons.length - 1;
    }

    if (nextIndex >= 0) {
      event.preventDefault();
      const targetButton = buttons[nextIndex];
      targetButton?.focus();
    }
  };

  return (
    <div data-slot="variant-selector" className="space-y-4">
      {axisStates.map((axis) => {
        const selectedOption = axis.options.find((opt) => opt.selected) ?? null;

        return (
          <fieldset
            key={axis.attributeId}
            data-slot="variant-axis-group"
            data-axis-code={axis.attributeCode}
            className="space-y-2.5"
          >
            <legend className="flex flex-wrap items-baseline gap-2 text-sm">
              <span className="font-semibold text-ink">{axis.attributeLabel}</span>
              <span className="text-xs text-ink-muted">
                {selectedOption ? selectedOption.valueLabel : "Choose an option"}
              </span>
            </legend>

            <div
              role="radiogroup"
              aria-label={axis.attributeLabel}
              className="flex flex-wrap gap-2"
              onKeyDown={(event) => handleGroupKeyDown(event, axis.options.length)}
            >
              {axis.options.map((option) => {
                const isIncompatible = !option.compatibleWithCurrentSelection;
                const isOos =
                  option.compatibleWithCurrentSelection && !option.inStockWithCurrentSelection;

                return (
                  <button
                    key={option.attributeValueId}
                    type="button"
                    role="radio"
                    aria-checked={option.selected}
                    data-slot="variant-option"
                    data-axis-code={axis.attributeCode}
                    data-value-code={option.valueCode}
                    data-selected={option.selected ? "true" : "false"}
                    data-compatible={option.compatibleWithCurrentSelection ? "true" : "false"}
                    data-in-stock={option.inStockWithCurrentSelection ? "true" : "false"}
                    aria-label={
                      isIncompatible
                        ? `${option.valueLabel} (not paired with current selection — select to switch)`
                        : isOos
                          ? `${option.valueLabel} (Out of stock)`
                          : option.valueLabel
                    }
                    title={
                      isIncompatible
                        ? "Not paired with current selection — click to switch"
                        : undefined
                    }
                    onClick={() => onSelectOption(axis.attributeId, option.attributeValueId)}
                    className={cn(
                      "inline-flex min-h-[44px] min-w-[52px] items-center justify-center rounded-[6px] border px-3.5 py-2 text-sm focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus",
                      option.selected
                        ? "border-ink bg-ink font-semibold text-surface shadow-xs"
                        : isIncompatible
                          ? "border-dashed border-border/80 bg-surface-subtle/70 text-ink-subtle hover:border-ink-muted hover:text-ink"
                          : isOos
                            ? "border-border bg-surface-subtle text-ink-muted hover:border-border-hover hover:text-ink"
                            : "border-border bg-surface text-ink hover:border-border-hover hover:bg-surface-subtle/60",
                    )}
                  >
                    <span>{option.valueLabel}</span>
                    {isOos && !option.selected ? (
                      <span className="ml-1.5 text-[11px] font-normal text-ink-subtle">
                        (Out of stock)
                      </span>
                    ) : null}
                  </button>
                );
              })}
            </div>
          </fieldset>
        );
      })}

      {allowClear ? (
        <div>
          <Button
            type="button"
            variant="ghost"
            size="sm"
            onClick={onClearSelections}
            data-slot="variant-clear-button"
            className="px-0 text-xs text-ink-muted underline underline-offset-4 hover:bg-transparent hover:text-ink"
          >
            Clear selection
          </Button>
        </div>
      ) : null}

      <div aria-live="polite" data-slot="variant-selection-feedback">
        {status === "INCOMPLETE_SELECTION" && missingAxes.length > 0 ? (
          <p className="text-xs text-ink-muted">
            Select {missingAxes.map((axis) => axis.attributeLabel).join(" and ")} to view the exact
            SKU and stock availability.
          </p>
        ) : null}

        {status === "INVALID_COMBINATION" ? (
          <Alert
            tone="warning"
            title="Selected combination is unavailable"
            action={
              <Button type="button" variant="outline" size="sm" onClick={onClearSelections}>
                Reset
              </Button>
            }
          >
            That option pairing does not exist in this merchant catalog. Choose another combination
            or reset options.
          </Alert>
        ) : null}

        {status === "UNAVAILABLE_VARIANT" && resolvedVariant ? (
          <Alert tone="neutral" title="Currently out of stock">
            Variant SKU {resolvedVariant.sku} has no sellable stock right now. Select another option
            where available.
          </Alert>
        ) : null}
      </div>
    </div>
  );
}
