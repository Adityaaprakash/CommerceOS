import { formatMinorCurrency } from "@commerceos/ui";
import type { CartSelectionModel } from "../../lib/cart/cart-contract";

export interface CartItemConfigurationProps {
  readonly selections: readonly CartSelectionModel[];
}

export function CartItemConfiguration({
  selections,
}: CartItemConfigurationProps): React.JSX.Element | null {
  if (selections.length === 0) {
    return null;
  }

  return (
    <ul
      data-slot="cart-item-configuration"
      aria-label="Selected customizations and add-ons"
      className="mt-1.5 space-y-1 text-xs text-ink-muted"
    >
      {selections.map((sel) => (
        <li
          key={`${sel.addonId}-${sel.normalizedValue}`}
          className="flex flex-wrap items-baseline justify-between gap-x-3 gap-y-0.5 break-words"
        >
          <span className="min-w-0 break-words">
            <span className="font-medium text-ink">{sel.label}:</span>{" "}
            <span className="break-all sm:break-words">
              {sel.type === "OPTION_COMPONENT" &&
              (sel.normalizedValue === "SELECTED" || sel.normalizedValue === "true")
                ? "Included"
                : sel.normalizedValue}
            </span>
          </span>
          {sel.unitPriceDeltaMinor > 0 ? (
            <span className="cos-tabular shrink-0 text-[11px] text-ink-subtle">
              +{formatMinorCurrency(sel.unitPriceDeltaMinor, "INR")}/unit
            </span>
          ) : null}
        </li>
      ))}
    </ul>
  );
}
