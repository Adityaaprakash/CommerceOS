"use client";

import * as React from "react";
import { Button, formatMinorCurrency } from "@commerceos/ui";
import type { PurchaseReadinessResult } from "../../lib/storefront/purchase-readiness";

export interface StickyMobilePurchaseBarProps {
  readonly configurationSummary: string;
  readonly priceMinor: number;
  readonly currency: "INR";
  readonly readiness: PurchaseReadinessResult;
  readonly onAddToCart?: () => void;
  readonly adding?: boolean;
  readonly disabled?: boolean;
}

function isEditableElement(target: EventTarget | null): boolean {
  if (!(target instanceof HTMLElement)) {
    return false;
  }
  const tag = target.tagName;
  if (tag === "INPUT" || tag === "TEXTAREA" || tag === "SELECT") {
    const inputType = (target as HTMLInputElement).type?.toLowerCase();
    return inputType !== "checkbox" && inputType !== "radio" && inputType !== "button";
  }
  return target.isContentEditable;
}

export function StickyMobilePurchaseBar({
  configurationSummary,
  priceMinor,
  currency,
  readiness,
  onAddToCart,
  adding = false,
  disabled = false,
}: StickyMobilePurchaseBarProps) {
  const [inputFocused, setInputFocused] = React.useState(false);
  const [keyboardShrunk, setKeyboardShrunk] = React.useState(false);

  React.useEffect(() => {
    const handleFocusIn = (event: FocusEvent) => {
      if (isEditableElement(event.target)) {
        setInputFocused(true);
      }
    };
    const handleFocusOut = () => {
      window.setTimeout(() => {
        setInputFocused(isEditableElement(document.activeElement));
      }, 0);
    };

    document.addEventListener("focusin", handleFocusIn, true);
    document.addEventListener("focusout", handleFocusOut, true);

    const vv = window.visualViewport;
    const baseHeight = vv ? vv.height : window.innerHeight;
    const handleResize = () => {
      if (!vv) {
        return;
      }
      setKeyboardShrunk(vv.height < baseHeight * 0.78);
    };
    vv?.addEventListener("resize", handleResize);

    return () => {
      document.removeEventListener("focusin", handleFocusIn, true);
      document.removeEventListener("focusout", handleFocusOut, true);
      vv?.removeEventListener("resize", handleResize);
    };
  }, []);

  const hiddenForKeyboard = inputFocused || keyboardShrunk;

  return (
    <div
      data-slot="sticky-mobile-purchase-bar"
      data-unstuck-for-input={hiddenForKeyboard ? "true" : "false"}
      aria-hidden={hiddenForKeyboard ? "true" : undefined}
      className={
        hiddenForKeyboard
          ? "hidden md:hidden"
          : "fixed inset-x-0 bottom-0 z-30 border-t border-border bg-surface/98 px-4 pt-3 pb-[max(0.75rem,env(safe-area-inset-bottom))] shadow-lg backdrop-blur-sm md:hidden"
      }
    >
      <div className="mx-auto flex max-w-lg items-center justify-between gap-3">
        <div className="min-w-0">
          <div className="cos-tabular truncate text-base font-semibold text-ink">
            {formatMinorCurrency(priceMinor, currency)}
          </div>
          <div className="truncate text-[11px] text-ink-muted">{configurationSummary}</div>
        </div>
        <Button
          type="button"
          variant={readiness.ready ? "primary" : "outline"}
          size="sm"
          disabled={!readiness.ready || !onAddToCart || disabled || adding}
          loading={adding}
          loadingText="Adding…"
          onClick={onAddToCart}
          tabIndex={hiddenForKeyboard ? -1 : 0}
          data-slot="sticky-purchase-cta"
          className="min-h-[44px] max-w-[58%] shrink-0 px-3 text-xs"
        >
          <span className="truncate">{adding ? "Adding…" : readiness.label}</span>
        </Button>
      </div>
    </div>
  );
}
