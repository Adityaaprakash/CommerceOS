import { useMemo, useState } from "react";
import type {
  AddonDefinitionResponse,
  ProductAddonBindingResponse,
  VariantResponse,
} from "@commerceos/api-client";
import { Alert, Badge, Checkbox, Field, Input, Select } from "@commerceos/ui";
import { SurfaceCard } from "../../../components/layout/PagePrimitives";
import {
  calculatePreviewPricing,
  countGraphemes,
  getCharacterClassMeta,
  resolveEffectiveNumberSchema,
  resolveEffectiveTextSchema,
  validatePreviewNumberValue,
  validatePreviewTextValue,
} from "../validation/addon-validation";
import { formatMinorInr } from "../validation/catalog-money";

export interface ProductCustomizationPreviewProps {
  readonly bindings: readonly ProductAddonBindingResponse[];
  readonly definitionsById: ReadonlyMap<string, AddonDefinitionResponse>;
  readonly variants: readonly VariantResponse[];
}

export function ProductCustomizationPreview({
  bindings,
  definitionsById,
  variants,
}: ProductCustomizationPreviewProps) {
  const activeVariants = useMemo(() => variants.filter((v) => v.active && v.id), [variants]);
  const [selectedVariantId, setSelectedVariantId] = useState("");
  const [textValues, setTextValues] = useState<Record<string, string>>({});
  const [numberValues, setNumberValues] = useState<Record<string, string>>({});
  const [enabledOptionalIds, setEnabledOptionalIds] = useState<Record<string, boolean>>({});

  const effectiveVariant =
    activeVariants.find((v) => v.id === selectedVariantId) ?? activeVariants[0] ?? null;
  const basePricePaise =
    typeof effectiveVariant?.pricePaise === "number" ? effectiveVariant.pricePaise : 0;

  const selectedOptionalSet = useMemo(() => {
    const set = new Set<string>();
    for (const binding of bindings) {
      if (!binding.addonId || binding.constraints?.required || !binding.active) continue;
      if (binding.type === "TEXT" && (textValues[binding.addonId] ?? "").trim().length > 0) {
        set.add(binding.addonId);
      } else if (binding.type === "NUMBER" && (numberValues[binding.addonId] ?? "").length > 0) {
        set.add(binding.addonId);
      } else if (binding.type === "OPTION_COMPONENT" && enabledOptionalIds[binding.addonId]) {
        set.add(binding.addonId);
      }
    }
    return set;
  }, [bindings, enabledOptionalIds, numberValues, textValues]);

  const pricing = useMemo(
    () => calculatePreviewPricing(basePricePaise, bindings, selectedOptionalSet),
    [basePricePaise, bindings, selectedOptionalSet],
  );

  return (
    <SurfaceCard
      title="Shopper configuration preview"
      description="Informational preview using shared @commerceos/validation rules. Backend cart and checkout pricing remain authoritative."
    >
      <div className="space-y-4">
        {activeVariants.length > 0 ? (
          <Field label="Preview base variant">
            <Select
              value={effectiveVariant?.id ?? ""}
              onChange={(e) => setSelectedVariantId(e.target.value)}
            >
              {activeVariants.map((v) => (
                <option key={v.id} value={v.id}>
                  {v.sku} —{" "}
                  {typeof v.pricePaise === "number" ? formatMinorInr(v.pricePaise) : "₹0.00"}
                </option>
              ))}
            </Select>
          </Field>
        ) : (
          <Alert tone="warning" title="No active variant">
            No active SKU variant exists yet; base price is shown as ₹0.00 until an active variant
            is available.
          </Alert>
        )}

        {bindings.length === 0 ? (
          <p className="text-sm text-ink-muted">
            Bind one or more add-on definitions above to preview shopper inputs and pricing.
          </p>
        ) : (
          <div className="space-y-4 rounded-[8px] border border-border bg-surface-subtle/40 p-4">
            {bindings.map((binding) => {
              const addonId = binding.addonId ?? "";
              const def = definitionsById.get(addonId);
              const isRequired = Boolean(binding.constraints?.required);
              const priceLabel =
                typeof binding.pricePaise === "number" && binding.pricePaise > 0
                  ? `+ ${formatMinorInr(binding.pricePaise)}`
                  : "Free (₹0.00)";

              if (!binding.active) {
                return (
                  <div
                    key={addonId}
                    className="flex flex-wrap items-center justify-between gap-2 rounded-[6px] border border-border bg-surface p-3 text-sm opacity-75"
                  >
                    <span className="font-medium text-ink">{binding.label}</span>
                    <Badge tone="warning">Inactive — hidden from shoppers</Badge>
                  </div>
                );
              }

              if (binding.type === "TEXT") {
                const eff = resolveEffectiveTextSchema(def?.validationSchema, binding.constraints);
                const rawVal = textValues[addonId] ?? "";
                const validation = rawVal.length > 0 ? validatePreviewTextValue(rawVal, eff) : null;
                const ccMeta = getCharacterClassMeta(eff.characterClass);
                return (
                  <Field
                    key={addonId}
                    label={
                      <span className="inline-flex flex-wrap items-center gap-2">
                        <span>{binding.label}</span>
                        <Badge tone={isRequired ? "warning" : "neutral"}>
                          {isRequired ? "Mandatory" : "Optional"}
                        </Badge>
                        <span className="cos-tabular text-xs font-normal text-ink-muted">
                          {priceLabel}
                        </span>
                      </span>
                    }
                    required={isRequired}
                    description={`${eff.minGraphemes}–${eff.maxGraphemes} graphemes (${countGraphemes(rawVal)}/${eff.maxGraphemes}) · ${ccMeta.hint}${eff.uppercaseFold ? " · auto-uppercase" : ""}`}
                    error={validation && !validation.ok ? validation.error : undefined}
                  >
                    <Input
                      value={rawVal}
                      onChange={(e) =>
                        setTextValues((prev) => ({ ...prev, [addonId]: e.target.value }))
                      }
                      placeholder="Try entering customization text…"
                    />
                    {validation && validation.ok ? (
                      <p className="text-xs text-success">
                        Normalized value: <code className="font-mono">{validation.normalized}</code>
                      </p>
                    ) : null}
                  </Field>
                );
              }

              if (binding.type === "NUMBER") {
                const eff = resolveEffectiveNumberSchema(
                  def?.validationSchema,
                  binding.constraints,
                );
                const rawVal = numberValues[addonId] ?? "";
                const validation =
                  rawVal.length > 0 ? validatePreviewNumberValue(rawVal, eff) : null;
                return (
                  <Field
                    key={addonId}
                    label={
                      <span className="inline-flex flex-wrap items-center gap-2">
                        <span>{binding.label}</span>
                        <Badge tone={isRequired ? "warning" : "neutral"}>
                          {isRequired ? "Mandatory" : "Optional"}
                        </Badge>
                        <span className="cos-tabular text-xs font-normal text-ink-muted">
                          {priceLabel}
                        </span>
                      </span>
                    }
                    required={isRequired}
                    description={`${eff.minDigits}–${eff.maxDigits} ASCII digit(s); leading zeros like "07" are preserved as strings.`}
                    error={validation && !validation.ok ? validation.error : undefined}
                  >
                    <Input
                      type="text"
                      inputMode="numeric"
                      value={rawVal}
                      onChange={(e) =>
                        setNumberValues((prev) => ({ ...prev, [addonId]: e.target.value }))
                      }
                      placeholder='e.g., "07"'
                    />
                  </Field>
                );
              }

              // OPTION_COMPONENT
              const checked = isRequired || Boolean(enabledOptionalIds[addonId]);
              return (
                <div
                  key={addonId}
                  className="rounded-[6px] border border-border bg-surface px-3 py-2"
                >
                  <Checkbox
                    checked={checked}
                    disabled={isRequired || !binding.componentAvailable}
                    onChange={(e) =>
                      setEnabledOptionalIds((prev) => ({ ...prev, [addonId]: e.target.checked }))
                    }
                    label={
                      <span className="inline-flex flex-wrap items-center gap-2">
                        <span>{binding.label}</span>
                        <Badge tone={isRequired ? "warning" : "neutral"}>
                          {isRequired ? "Mandatory" : "Optional"}
                        </Badge>
                        {!binding.componentAvailable ? (
                          <Badge tone="danger">Component unavailable</Badge>
                        ) : null}
                        <span className="cos-tabular text-xs font-normal text-ink-muted">
                          {priceLabel}
                        </span>
                      </span>
                    }
                    description={
                      binding.componentSku
                        ? `Linked SKU: ${binding.componentSku}`
                        : "Stock-backed option component"
                    }
                  />
                </div>
              );
            })}
          </div>
        )}

        <div className="rounded-[8px] border border-border bg-surface p-4 text-sm">
          <p className="mb-2 text-xs font-semibold uppercase tracking-[0.04em] text-ink-muted">
            Price breakdown (informational)
          </p>
          {pricing.overflowed ? (
            <Alert tone="danger" title="Price exceeds safe bounds">
              Configured price total exceeded safe integer-paise bounds.
            </Alert>
          ) : (
            <dl className="space-y-1.5">
              <div className="flex items-center justify-between gap-2">
                <dt className="text-ink-muted">Base variant price</dt>
                <dd className="cos-tabular font-medium text-ink">
                  {formatMinorInr(pricing.basePricePaise)}
                </dd>
              </div>
              <div className="flex items-center justify-between gap-2">
                <dt className="text-ink-muted">Mandatory customization charges</dt>
                <dd className="cos-tabular font-medium text-ink">
                  {formatMinorInr(pricing.mandatoryTotalPaise)}
                </dd>
              </div>
              <div className="flex items-center justify-between gap-2">
                <dt className="text-ink-muted">Selected optional charges</dt>
                <dd className="cos-tabular font-medium text-ink">
                  {formatMinorInr(pricing.optionalSelectedTotalPaise)}
                </dd>
              </div>
              <div className="flex items-center justify-between gap-2 border-t border-border pt-2">
                <dt className="font-semibold text-ink">Estimated configured unit price</dt>
                <dd className="cos-tabular font-semibold text-ink">
                  {formatMinorInr(pricing.configuredTotalPaise)}
                </dd>
              </div>
            </dl>
          )}
        </div>
      </div>
    </SurfaceCard>
  );
}
