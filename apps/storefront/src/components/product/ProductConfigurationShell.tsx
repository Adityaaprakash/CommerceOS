"use client";

import * as React from "react";
import {
  AvailabilityBadge,
  Badge,
  Divider,
  Heading,
  PriceDisplay,
  Stack,
  Text,
} from "@commerceos/ui";
import type { ProductDetailModel } from "../../lib/storefront/product-detail-types";
import {
  clearVariantSelections,
  resolveInitialVariantSelections,
  resolveVariantSelectionState,
  selectVariantOption,
} from "../../lib/storefront/variant-selection";
import { ProductGallery } from "./ProductGallery";
import { ProductVariantSelector } from "./ProductVariantSelector";

export interface ProductConfigurationShellProps {
  readonly product: ProductDetailModel;
  readonly brandName: string;
  readonly initialSkuParam?: string | null;
  readonly initialVariantIdParam?: string | null;
  readonly descriptionSlot: React.ReactNode;
  readonly informationSlot: React.ReactNode;
  readonly footerLinkSlot: React.ReactNode;
}

export function ProductConfigurationShell({
  product,
  brandName,
  initialSkuParam,
  initialVariantIdParam,
  descriptionSlot,
  informationSlot,
  footerLinkSlot,
}: ProductConfigurationShellProps) {
  const [selectedOptions, setSelectedOptions] = React.useState<Readonly<Record<string, string>>>(
    () =>
      resolveInitialVariantSelections(product, {
        sku: initialSkuParam,
        variantId: initialVariantIdParam,
      }),
  );

  const resolution = React.useMemo(
    () => resolveVariantSelectionState(product, selectedOptions),
    [product, selectedOptions],
  );

  const { resolvedVariant, availabilityState, purchaseBoundary } = resolution;

  const syncVariantUrlParam = React.useCallback((sku: string | null) => {
    if (typeof window === "undefined") {
      return;
    }
    try {
      const url = new URL(window.location.href);
      url.searchParams.delete("variant");
      if (sku) {
        url.searchParams.set("sku", sku);
      } else {
        url.searchParams.delete("sku");
      }
      window.history.replaceState(window.history.state, "", `${url.pathname}${url.search}`);
    } catch {
      // Ignore non-standard history environments cleanly.
    }
  }, []);

  const handleSelectOption = React.useCallback(
    (attributeId: string, attributeValueId: string) => {
      const next = selectVariantOption(product, selectedOptions, attributeId, attributeValueId);
      setSelectedOptions(next);
      const nextState = resolveVariantSelectionState(product, next);
      syncVariantUrlParam(nextState.resolvedVariant?.sku ?? null);
    },
    [product, selectedOptions, syncVariantUrlParam],
  );

  const handleClearSelections = React.useCallback(() => {
    const cleared = clearVariantSelections();
    setSelectedOptions(cleared);
    syncVariantUrlParam(null);
  }, [syncVariantUrlParam]);

  return (
    <div
      className="grid grid-cols-1 items-start gap-8 lg:grid-cols-12 lg:gap-12"
      data-slot="product-configuration-shell"
      data-configuration-status={resolution.status}
      data-resolved-variant-id={purchaseBoundary.variantId ?? ""}
      data-resolved-sku={purchaseBoundary.sku ?? ""}
    >
      <div className="min-w-0 lg:sticky lg:top-20 lg:col-span-5">
        <ProductGallery productTitle={product.title} images={resolution.galleryImages} />
      </div>

      <div className="min-w-0 lg:col-span-7">
        <Stack gap="md">
          <div className="space-y-2">
            <Text variant="caption" className="break-words text-accent-ink">
              {brandName}
            </Text>
            <Heading as="h1" variant="page" className="break-words">
              {product.title}
            </Heading>
          </div>

          <div className="flex flex-wrap items-center gap-3" data-slot="pdp-price-and-stock">
            {resolution.displayPrice ? (
              <PriceDisplay
                amountMinor={resolution.displayPrice.amountMinor}
                compareAtMinor={resolution.displayPrice.compareAtMinor}
                currency={resolution.displayPrice.currency}
                className="text-xl"
              />
            ) : resolution.displayPriceSummary.isRange ? (
              <div data-slot="price-display" className="inline-flex flex-wrap items-baseline gap-2">
                <span className="cos-tabular text-xl font-semibold text-ink">
                  {resolution.displayPriceSummary.formattedPrice}
                </span>
              </div>
            ) : (
              <PriceDisplay
                amountMinor={resolution.displayPriceSummary.minAmountMinor}
                compareAtMinor={resolution.displayPriceSummary.compareAtMinor}
                currency={resolution.displayPriceSummary.currency}
                className="text-xl"
              />
            )}

            {availabilityState === "SELECTION_REQUIRED" ? (
              <Badge tone="neutral" data-slot="selection-pending-badge">
                Select options
              </Badge>
            ) : (
              <AvailabilityBadge state={availabilityState} />
            )}

            {product.codAllowed ? <Badge tone="neutral">Cash on delivery eligible</Badge> : null}
          </div>

          <div
            className="flex flex-wrap items-center gap-x-4 gap-y-1 text-xs text-ink-subtle"
            data-slot="pdp-sku-line"
          >
            {resolvedVariant ? (
              <>
                <span>SKU: {resolvedVariant.sku}</span>
                {resolvedVariant.weightG !== null ? (
                  <span>Weight: {resolvedVariant.weightG} g</span>
                ) : null}
              </>
            ) : (
              <span>Select all options to confirm SKU</span>
            )}
          </div>

          {descriptionSlot}

          <Divider />

          {resolution.axisStates.length > 0 ? (
            <ProductVariantSelector
              resolution={resolution}
              onSelectOption={handleSelectOption}
              onClearSelections={handleClearSelections}
            />
          ) : resolvedVariant ? (
            <div className="space-y-2" data-slot="pdp-single-variant-summary">
              <Text variant="subtle" className="text-xs">
                Standard configuration ({resolvedVariant.optionSignature}) — SKU{" "}
                {resolvedVariant.sku}
              </Text>
              {!resolvedVariant.inStock ? (
                <Text variant="subtle" className="text-xs text-ink-muted">
                  This item is currently out of stock.
                </Text>
              ) : null}
            </div>
          ) : product.variants.length > 1 ? (
            <div className="space-y-2.5" data-slot="pdp-variant-summary">
              <Heading as="h2" variant="card">
                Available configurations
              </Heading>
              <ul className="space-y-2" aria-label="Product configurations">
                {product.variants.map((variant) => (
                  <li
                    key={variant.id}
                    className="flex flex-wrap items-center justify-between gap-2 rounded-[6px] border border-border bg-surface px-3 py-2.5 text-sm"
                  >
                    <div className="min-w-0">
                      <span className="break-words font-medium text-ink">
                        {variant.optionSignature}
                      </span>
                      <span className="ml-2 text-xs text-ink-subtle">SKU {variant.sku}</span>
                    </div>
                    <div className="flex items-center gap-3">
                      <span className="cos-tabular font-medium text-ink">
                        {variant.price.formattedPrice}
                      </span>
                      <AvailabilityBadge state={variant.inStock ? "IN_STOCK" : "OUT_OF_STOCK"} />
                    </div>
                  </li>
                ))}
              </ul>
            </div>
          ) : null}

          {informationSlot}
          {footerLinkSlot}
        </Stack>
      </div>
    </div>
  );
}
