"use client";

import * as React from "react";
import { formatMinorCurrency, Badge } from "@commerceos/ui";
import type { LocalCustomizationSummary } from "../../lib/storefront/product-customization";

export type PreviewSyncStatus = "IDLE" | "PENDING" | "VERIFIED" | "ERROR";

export interface CustomizationSummaryProps {
  readonly summary: LocalCustomizationSummary;
  readonly previewStatus: PreviewSyncStatus;
  readonly serverErrorMessage?: string | null;
  readonly serverVerifiedUnitPricePaise?: number | null;
  readonly serverVerifiedLineSubtotalPaise?: number | null;
  readonly serverVerifiedAddonDeltaPaise?: number | null;
}

export function CustomizationSummary({
  summary,
  previewStatus,
  serverErrorMessage,
  serverVerifiedUnitPricePaise,
  serverVerifiedLineSubtotalPaise,
  serverVerifiedAddonDeltaPaise,
}: CustomizationSummaryProps) {
  const effectiveAddonDelta =
    previewStatus === "VERIFIED" && serverVerifiedAddonDeltaPaise != null
      ? serverVerifiedAddonDeltaPaise
      : summary.addonUnitDeltaPaise;
  const effectiveUnitTotal =
    previewStatus === "VERIFIED" && serverVerifiedUnitPricePaise != null
      ? serverVerifiedUnitPricePaise
      : summary.configuredUnitPricePaise;
  const effectiveLineTotal =
    previewStatus === "VERIFIED" && serverVerifiedLineSubtotalPaise != null
      ? serverVerifiedLineSubtotalPaise
      : summary.lineSubtotalPaise;

  return (
    <div
      data-slot="customization-summary"
      data-preview-status={previewStatus}
      aria-live="polite"
      className="space-y-3 rounded-[8px] border border-border bg-surface-subtle/60 p-4 text-sm"
    >
      <div className="flex flex-wrap items-center justify-between gap-2">
        <h3 className="text-xs font-semibold uppercase tracking-[0.06em] text-ink-subtle">
          Configuration summary
        </h3>
        {previewStatus === "VERIFIED" ? (
          <Badge tone="success" data-slot="preview-verified-badge">
            Server verified
          </Badge>
        ) : previewStatus === "PENDING" ? (
          <Badge tone="neutral" data-slot="preview-pending-badge">
            Checking…
          </Badge>
        ) : previewStatus === "ERROR" ? (
          <Badge tone="warning" data-slot="preview-error-badge">
            Estimate only
          </Badge>
        ) : (
          <Badge tone="neutral">Estimate</Badge>
        )}
      </div>

      <dl className="space-y-1.5 text-xs">
        <div className="flex items-baseline justify-between gap-3">
          <dt className="text-ink-muted">Base variant price</dt>
          <dd className="cos-tabular font-medium text-ink">
            {formatMinorCurrency(summary.baseUnitPricePaise, "INR")}
          </dd>
        </div>

        {summary.lines.map((line) => (
          <div key={line.addonId} className="flex items-baseline justify-between gap-3">
            <dt className="min-w-0 truncate text-ink-muted">
              {line.label}: <span className="font-medium text-ink">{line.displayValue}</span>
            </dt>
            <dd className="cos-tabular shrink-0 text-ink">{line.formattedCharge}</dd>
          </div>
        ))}

        {summary.lines.length > 0 ? (
          <div className="flex items-baseline justify-between gap-3 border-t border-border/70 pt-1.5">
            <dt className="text-ink-muted">Customization delta (per unit)</dt>
            <dd className="cos-tabular font-medium text-ink">
              +{formatMinorCurrency(effectiveAddonDelta, "INR")}
            </dd>
          </div>
        ) : null}

        <div className="flex items-baseline justify-between gap-3 border-t border-border pt-2 text-sm">
          <dt className="font-semibold text-ink">
            {summary.quantity > 1
              ? `Subtotal (${summary.quantity} × unit)`
              : "Configured unit price"}
          </dt>
          <dd className="cos-tabular font-semibold text-ink" data-slot="configured-line-total">
            {summary.overflow
              ? "Amount out of range"
              : formatMinorCurrency(
                  summary.quantity > 1 ? effectiveLineTotal : effectiveUnitTotal,
                  "INR",
                )}
          </dd>
        </div>

        {summary.quantity > 1 && !summary.overflow ? (
          <div className="flex items-baseline justify-between gap-3 text-[11px] text-ink-subtle">
            <dt>Per unit</dt>
            <dd className="cos-tabular">{formatMinorCurrency(effectiveUnitTotal, "INR")}</dd>
          </div>
        ) : null}
      </dl>

      {serverErrorMessage ? (
        <p role="alert" className="text-xs font-medium text-danger">
          {serverErrorMessage}
        </p>
      ) : (
        <p className="text-[11px] text-ink-subtle">
          Final prices, taxes, and stock are revalidated server-side when adding to cart in a later
          release.
        </p>
      )}
    </div>
  );
}
