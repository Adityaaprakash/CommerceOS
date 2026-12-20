"use client";

import * as React from "react";
import { Ruler } from "lucide-react";
import { Button, Dialog, cn } from "@commerceos/ui";
import {
  convertMeasurement,
  formatMeasurementValue,
  type SizeGuideModel,
  type SizeGuideUnit,
} from "../../lib/storefront/size-guide";

export interface ProductSizeGuideProps {
  readonly productTitle: string;
  readonly sizeGuide: SizeGuideModel;
}

export function ProductSizeGuide({ productTitle, sizeGuide }: ProductSizeGuideProps) {
  const [open, setOpen] = React.useState(false);
  const [unit, setUnit] = React.useState<SizeGuideUnit>(sizeGuide.sourceUnit);

  const handleToggleKeyDown = (event: React.KeyboardEvent<HTMLDivElement>) => {
    if (
      event.key === "ArrowLeft" ||
      event.key === "ArrowRight" ||
      event.key === "ArrowUp" ||
      event.key === "ArrowDown"
    ) {
      event.preventDefault();
      setUnit((prev) => (prev === "CM" ? "IN" : "CM"));
    }
  };

  return (
    <div data-slot="product-size-guide">
      <Button
        type="button"
        variant="ghost"
        size="sm"
        onClick={() => setOpen(true)}
        data-slot="size-guide-trigger"
        className="min-h-[44px] gap-1.5 px-2 text-xs font-medium text-ink underline underline-offset-4 hover:bg-surface-subtle"
      >
        <Ruler className="h-3.5 w-3.5" aria-hidden="true" />
        <span>Size guide</span>
      </Button>

      <Dialog
        open={open}
        onClose={() => setOpen(false)}
        title={`Size guide — ${productTitle}`}
        description={`Measurements shown in ${unit === "CM" ? "centimetres (cm)" : "inches (in)"}. Source measurements stored in ${sizeGuide.sourceUnit}.`}
        closeLabel="Close size guide"
        className="max-w-2xl"
      >
        <div className="space-y-4" data-slot="size-guide-dialog-body">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <span className="text-xs font-medium text-ink-muted">Display unit</span>
            <div
              role="radiogroup"
              aria-label="Measurement unit"
              className="inline-flex rounded-[6px] border border-border bg-surface-subtle p-0.5"
              onKeyDown={handleToggleKeyDown}
            >
              {(["CM", "IN"] as const).map((candidate) => {
                const selected = unit === candidate;
                return (
                  <button
                    key={candidate}
                    type="button"
                    role="radio"
                    aria-checked={selected}
                    data-slot="size-guide-unit-toggle"
                    data-unit={candidate}
                    onClick={() => setUnit(candidate)}
                    className={cn(
                      "inline-flex min-h-[40px] min-w-[60px] items-center justify-center rounded-[4px] px-3 text-xs font-semibold focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus",
                      selected ? "bg-ink text-surface shadow-xs" : "text-ink-muted hover:text-ink",
                    )}
                  >
                    {candidate === "CM" ? "cm" : "in"}
                  </button>
                );
              })}
            </div>
          </div>

          <div
            className="w-full overflow-x-auto rounded-[6px] border border-border"
            data-slot="size-guide-table-scroll"
          >
            <table className="w-full border-collapse text-left text-sm">
              <caption className="sr-only">
                Measurement table for {productTitle} in {unit === "CM" ? "centimetres" : "inches"}
              </caption>
              <thead className="border-b border-border bg-surface-subtle">
                <tr>
                  <th
                    scope="col"
                    className="whitespace-nowrap px-3 py-2.5 text-xs font-semibold uppercase tracking-[0.05em] text-ink-subtle"
                  >
                    Size
                  </th>
                  {sizeGuide.columns.map((col) => (
                    <th
                      key={col.key}
                      scope="col"
                      className="whitespace-nowrap px-3 py-2.5 text-xs font-semibold uppercase tracking-[0.05em] text-ink-subtle"
                    >
                      {col.label} ({unit.toLowerCase()})
                    </th>
                  ))}
                </tr>
              </thead>
              <tbody className="divide-y divide-border bg-surface">
                {sizeGuide.rows.map((row) => (
                  <tr key={row.label}>
                    <th scope="row" className="whitespace-nowrap px-3 py-2.5 font-medium text-ink">
                      {row.label}
                    </th>
                    {sizeGuide.columns.map((col) => {
                      const raw = row.values[col.key] ?? null;
                      const converted =
                        raw === null ? null : convertMeasurement(raw, sizeGuide.sourceUnit, unit);
                      return (
                        <td
                          key={col.key}
                          className="cos-tabular whitespace-nowrap px-3 py-2.5 text-ink-muted"
                        >
                          {formatMeasurementValue(converted)}
                        </td>
                      );
                    })}
                  </tr>
                ))}
              </tbody>
            </table>
          </div>

          {sizeGuide.fitNotes ? (
            <p className="text-xs leading-relaxed text-ink-muted" data-slot="size-guide-fit-notes">
              {sizeGuide.fitNotes}
            </p>
          ) : null}
        </div>
      </Dialog>
    </div>
  );
}
