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
import {
  adaptProductAddons,
  buildLocalCustomizationSummary,
  mapServerViolationsToFields,
  validateCustomizationDraft,
  type CustomizationDraftMap,
  type CustomizationFieldErrorMap,
} from "../../lib/storefront/product-customization";
import type { ProductDetailModel } from "../../lib/storefront/product-detail-types";
import { adaptSizeGuide } from "../../lib/storefront/size-guide";
import {
  clearVariantSelections,
  resolveInitialVariantSelections,
  resolveVariantSelectionState,
  selectVariantOption,
} from "../../lib/storefront/variant-selection";
import { CustomizationSummary, type PreviewSyncStatus } from "./CustomizationSummary";
import { ProductCustomization } from "./ProductCustomization";
import { ProductGallery } from "./ProductGallery";
import { ProductSizeGuide } from "./ProductSizeGuide";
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

interface VerifiedPreviewSnapshot {
  readonly key: string;
  readonly addonUnitDeltaPaise: number;
  readonly configuredUnitPricePaise: number;
  readonly lineSubtotalPaise: number;
  readonly configurationHash: string;
  readonly inStock: boolean;
}

interface ServerPreviewErrorSnapshot {
  readonly key: string;
  readonly message: string;
  readonly fieldErrors: CustomizationFieldErrorMap;
  readonly globalErrors: readonly string[];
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

  const [customizationDraft, setCustomizationDraft] = React.useState<CustomizationDraftMap>({});
  const [touchedFields, setTouchedFields] = React.useState<Readonly<Record<string, boolean>>>({});
  const [verifiedPreview, setVerifiedPreview] = React.useState<VerifiedPreviewSnapshot | null>(
    null,
  );
  const [previewError, setPreviewError] = React.useState<ServerPreviewErrorSnapshot | null>(null);
  const [pendingPreviewKey, setPendingPreviewKey] = React.useState<string | null>(null);
  const requestSeqRef = React.useRef(0);
  const abortControllerRef = React.useRef<AbortController | null>(null);

  const sizeGuideModel = React.useMemo(
    () => adaptSizeGuide(product.sizeGuide),
    [product.sizeGuide],
  );
  const customizationFields = React.useMemo(
    () => adaptProductAddons(product.addons),
    [product.addons],
  );

  const resolution = React.useMemo(
    () => resolveVariantSelectionState(product, selectedOptions),
    [product, selectedOptions],
  );

  const { resolvedVariant, availabilityState, purchaseBoundary } = resolution;

  const localValidation = React.useMemo(
    () => validateCustomizationDraft(customizationFields, customizationDraft),
    [customizationFields, customizationDraft],
  );

  const quantity = 1;

  const currentConfigKey = React.useMemo(() => {
    if (!resolvedVariant) {
      return "";
    }
    const serializedSelections = localValidation.selections
      .map((s) => `${s.addonId}:${s.inputValue}`)
      .sort()
      .join("|");
    return `${product.slug}|${resolvedVariant.id}|q=${quantity}|${serializedSelections}`;
  }, [product.slug, resolvedVariant, localValidation.selections, quantity]);

  const localSummary = React.useMemo(
    () =>
      buildLocalCustomizationSummary(
        resolvedVariant?.price.amountMinor ?? product.priceSummary.minAmountMinor,
        customizationFields,
        localValidation.selections,
        quantity,
      ),
    [
      resolvedVariant,
      product.priceSummary.minAmountMinor,
      customizationFields,
      localValidation.selections,
      quantity,
    ],
  );

  const runServerPreview = React.useCallback(
    async (configKey: string, variantId: string, selections: typeof localValidation.selections) => {
      abortControllerRef.current?.abort();
      const controller = new AbortController();
      abortControllerRef.current = controller;
      const seq = ++requestSeqRef.current;

      setPendingPreviewKey(configKey);
      setPreviewError(null);

      try {
        const response = await fetch(
          `/api/v1/storefront/products/${encodeURIComponent(product.slug)}/configuration/preview`,
          {
            method: "POST",
            headers: {
              "Content-Type": "application/json",
              Accept: "application/json",
            },
            cache: "no-store",
            body: JSON.stringify({
              variantId,
              quantity,
              selections: selections.map((s) => ({
                addonId: s.addonId,
                inputValue: s.inputValue,
              })),
            }),
            signal: controller.signal,
          },
        );

        if (seq !== requestSeqRef.current) {
          return;
        }

        const payload = (await response.json().catch(() => null)) as Record<string, unknown> | null;
        if (seq !== requestSeqRef.current) {
          return;
        }

        if (!response.ok || !payload) {
          const violations = Array.isArray(payload?.violations)
            ? (payload.violations as readonly {
                readonly pointer?: string;
                readonly field?: string;
                readonly code?: string;
                readonly message?: string;
              }[])
            : [];
          const mapped = mapServerViolationsToFields(violations, selections, customizationFields);
          const fallbackMsg =
            typeof payload?.detail === "string" && payload.detail.trim().length > 0
              ? payload.detail.trim()
              : "Could not verify configuration pricing right now.";
          setVerifiedPreview(null);
          setPreviewError({
            key: configKey,
            message: fallbackMsg,
            fieldErrors: mapped.fieldErrors,
            globalErrors: mapped.globalErrors,
          });
          setPendingPreviewKey(null);
          return;
        }

        const addonDelta =
          typeof payload.addonUnitDeltaPaise === "number" ? payload.addonUnitDeltaPaise : NaN;
        const unitPrice =
          typeof payload.configuredUnitPricePaise === "number"
            ? payload.configuredUnitPricePaise
            : NaN;
        const lineSubtotal =
          typeof payload.lineSubtotalPaise === "number" ? payload.lineSubtotalPaise : NaN;
        const configHash =
          typeof payload.configurationHash === "string" ? payload.configurationHash : "";
        const inStock = payload.inStock === true;

        if (
          !Number.isSafeInteger(addonDelta) ||
          !Number.isSafeInteger(unitPrice) ||
          !Number.isSafeInteger(lineSubtotal) ||
          !configHash
        ) {
          setVerifiedPreview(null);
          setPreviewError({
            key: configKey,
            message: "Unexpected pricing preview response.",
            fieldErrors: {},
            globalErrors: [],
          });
          setPendingPreviewKey(null);
          return;
        }

        setVerifiedPreview({
          key: configKey,
          addonUnitDeltaPaise: addonDelta,
          configuredUnitPricePaise: unitPrice,
          lineSubtotalPaise: lineSubtotal,
          configurationHash: configHash,
          inStock,
        });
        setPreviewError(null);
        setPendingPreviewKey(null);
      } catch (err) {
        if ((err as { name?: string })?.name === "AbortError" || seq !== requestSeqRef.current) {
          return;
        }
        setVerifiedPreview(null);
        setPreviewError({
          key: configKey,
          message: "Unable to reach pricing verification service. Showing local estimate.",
          fieldErrors: {},
          globalErrors: [],
        });
        setPendingPreviewKey(null);
      }
    },
    [product.slug, customizationFields, quantity],
  );

  // Clean up any in-flight preview request on unmount and debounce valid previews.
  React.useEffect(() => {
    if (
      customizationFields.length === 0 ||
      !resolvedVariant ||
      !localValidation.valid ||
      !currentConfigKey
    ) {
      abortControllerRef.current?.abort();
      return;
    }

    const timer = window.setTimeout(() => {
      void runServerPreview(currentConfigKey, resolvedVariant.id, localValidation.selections);
    }, 300);

    return () => {
      window.clearTimeout(timer);
      abortControllerRef.current?.abort();
    };
  }, [
    customizationFields.length,
    resolvedVariant,
    localValidation.valid,
    localValidation.selections,
    currentConfigKey,
    runServerPreview,
  ]);

  const activeVerified =
    verifiedPreview && verifiedPreview.key === currentConfigKey ? verifiedPreview : null;
  const activePreviewError =
    previewError && previewError.key === currentConfigKey ? previewError : null;
  const isPreviewPending = pendingPreviewKey !== null && pendingPreviewKey === currentConfigKey;

  const previewStatus: PreviewSyncStatus = isPreviewPending
    ? "PENDING"
    : activeVerified
      ? "VERIFIED"
      : activePreviewError
        ? "ERROR"
        : "IDLE";

  const displayedFieldErrors = React.useMemo(() => {
    const merged: Record<string, string> = {};
    for (const [addonId, msg] of Object.entries(localValidation.fieldErrors)) {
      const field = customizationFields.find((f) => f.addonId === addonId);
      const raw = customizationDraft[addonId];
      const hasInput = typeof raw === "string" ? raw.length > 0 : raw === true;
      if (hasInput || touchedFields[addonId] || (field?.required && activePreviewError)) {
        merged[addonId] = msg;
      }
    }
    if (activePreviewError) {
      for (const [addonId, msg] of Object.entries(activePreviewError.fieldErrors)) {
        merged[addonId] = msg;
      }
    }
    return merged;
  }, [
    localValidation.fieldErrors,
    customizationFields,
    customizationDraft,
    touchedFields,
    activePreviewError,
  ]);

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

  const handleChangeCustomizationField = React.useCallback(
    (addonId: string, value: string | boolean) => {
      setCustomizationDraft((prev) => ({ ...prev, [addonId]: value }));
      setTouchedFields((prev) => ({ ...prev, [addonId]: true }));
    },
    [],
  );

  const handleBlurCustomizationField = React.useCallback((addonId: string) => {
    setTouchedFields((prev) => ({ ...prev, [addonId]: true }));
  }, []);

  const handleManualVerify = React.useCallback(() => {
    const nextTouched: Record<string, boolean> = {};
    for (const f of customizationFields) {
      nextTouched[f.addonId] = true;
    }
    setTouchedFields(nextTouched);
    if (!resolvedVariant || !currentConfigKey) {
      return;
    }
    void runServerPreview(currentConfigKey, resolvedVariant.id, localValidation.selections);
  }, [
    customizationFields,
    resolvedVariant,
    currentConfigKey,
    localValidation.selections,
    runServerPreview,
  ]);

  return (
    <div
      className="grid grid-cols-1 items-start gap-8 lg:grid-cols-12 lg:gap-12"
      data-slot="product-configuration-shell"
      data-configuration-status={resolution.status}
      data-resolved-variant-id={purchaseBoundary.variantId ?? ""}
      data-resolved-sku={purchaseBoundary.sku ?? ""}
      data-customization-valid={localValidation.valid ? "true" : "false"}
      data-preview-status={previewStatus}
      data-preview-config-hash={activeVerified?.configurationHash ?? ""}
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
            className="flex flex-wrap items-center justify-between gap-2 text-xs text-ink-subtle"
            data-slot="pdp-sku-line"
          >
            <div className="flex flex-wrap items-center gap-x-4 gap-y-1">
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
            {sizeGuideModel ? (
              <ProductSizeGuide productTitle={product.title} sizeGuide={sizeGuideModel} />
            ) : null}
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

          {customizationFields.length > 0 ? (
            <>
              <ProductCustomization
                fields={customizationFields}
                draft={customizationDraft}
                fieldErrors={displayedFieldErrors}
                globalErrors={[
                  ...localValidation.globalErrors,
                  ...(activePreviewError?.globalErrors ?? []),
                ]}
                onChangeField={handleChangeCustomizationField}
                onBlurField={handleBlurCustomizationField}
                onVerifyServer={handleManualVerify}
                verifying={isPreviewPending}
                canVerifyServer={Boolean(resolvedVariant)}
              />
              {resolvedVariant ? (
                <CustomizationSummary
                  summary={localSummary}
                  previewStatus={previewStatus}
                  serverErrorMessage={activePreviewError?.message ?? null}
                  serverVerifiedAddonDeltaPaise={activeVerified?.addonUnitDeltaPaise ?? null}
                  serverVerifiedUnitPricePaise={activeVerified?.configuredUnitPricePaise ?? null}
                  serverVerifiedLineSubtotalPaise={activeVerified?.lineSubtotalPaise ?? null}
                />
              ) : null}
            </>
          ) : null}

          {informationSlot}
          {footerLinkSlot}
        </Stack>
      </div>
    </div>
  );
}
