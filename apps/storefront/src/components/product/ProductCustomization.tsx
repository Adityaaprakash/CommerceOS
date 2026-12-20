"use client";

import * as React from "react";
import { Alert, Button, Field, Input, Text, cn } from "@commerceos/ui";
import {
  countGraphemes,
  describeCharacterRule,
  type CustomizationDraftMap,
  type CustomizationFieldErrorMap,
  type ProductCustomizationFieldModel,
} from "../../lib/storefront/product-customization";

export interface ProductCustomizationProps {
  readonly fields: readonly ProductCustomizationFieldModel[];
  readonly draft: CustomizationDraftMap;
  readonly fieldErrors: CustomizationFieldErrorMap;
  readonly globalErrors: readonly string[];
  readonly onChangeField: (addonId: string, value: string | boolean) => void;
  readonly onBlurField?: (addonId: string) => void;
  readonly onVerifyServer?: () => void;
  readonly verifying?: boolean;
  readonly canVerifyServer?: boolean;
}

export function ProductCustomization({
  fields,
  draft,
  fieldErrors,
  globalErrors,
  onChangeField,
  onBlurField,
  onVerifyServer,
  verifying = false,
  canVerifyServer = false,
}: ProductCustomizationProps) {
  if (fields.length === 0) {
    return null;
  }

  return (
    <section
      aria-label="Personalization and add-ons"
      data-slot="product-customization"
      className="space-y-4 border-t border-border pt-5"
    >
      <div className="flex flex-wrap items-baseline justify-between gap-2">
        <h2 className="text-sm font-semibold text-ink">Personalization &amp; add-ons</h2>
        <Text variant="subtle" className="text-xs">
          Charges validated server-side
        </Text>
      </div>

      {globalErrors.length > 0 ? (
        <Alert tone="warning" title="Customization needs attention">
          <ul className="list-disc space-y-1 pl-4 text-xs">
            {globalErrors.map((err, idx) => (
              <li key={idx}>{err}</li>
            ))}
          </ul>
        </Alert>
      ) : null}

      <div className="space-y-4">
        {fields.map((field) => {
          const error = fieldErrors[field.addonId];
          const ruleText = describeCharacterRule(field);

          if (field.type === "OPTION_COMPONENT") {
            const checked = draft[field.addonId] === true;
            return (
              <div
                key={field.addonId}
                data-slot="customization-field"
                data-addon-code={field.code}
                data-addon-type={field.type}
                className="space-y-1"
              >
                <label
                  className={cn(
                    "flex min-h-[48px] cursor-pointer items-center justify-between gap-3 rounded-[6px] border px-3.5 py-2.5 text-sm",
                    checked
                      ? "border-ink bg-surface-subtle"
                      : "border-border bg-surface hover:border-border-hover",
                    error && "border-danger",
                  )}
                >
                  <span className="flex min-w-0 items-center gap-3">
                    <input
                      type="checkbox"
                      checked={checked}
                      onChange={(event) => onChangeField(field.addonId, event.target.checked)}
                      onBlur={() => onBlurField?.(field.addonId)}
                      aria-invalid={error ? "true" : undefined}
                      className="h-4 w-4 shrink-0 accent-ink focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
                    />
                    <span className="min-w-0">
                      <span className="block break-words font-medium text-ink">
                        {field.label}
                        {field.required ? (
                          <span className="ml-1 text-danger" aria-hidden="true">
                            *
                          </span>
                        ) : null}
                      </span>
                      {field.componentSku ? (
                        <span className="block text-xs text-ink-subtle">
                          Component SKU: {field.componentSku}
                        </span>
                      ) : null}
                    </span>
                  </span>
                  <span className="cos-tabular shrink-0 text-xs font-semibold text-ink">
                    {field.formattedPriceDelta}
                  </span>
                </label>
                {error ? (
                  <p role="alert" className="text-xs font-medium text-danger">
                    {error}
                  </p>
                ) : null}
              </div>
            );
          }

          const value =
            typeof draft[field.addonId] === "string" ? (draft[field.addonId] as string) : "";
          const currentCount =
            field.type === "TEXT" ? countGraphemes(value.trim().normalize("NFC")) : value.length;
          const limit = field.type === "TEXT" ? field.maxGraphemes : field.maxDigits;

          return (
            <div
              key={field.addonId}
              data-slot="customization-field"
              data-addon-code={field.code}
              data-addon-type={field.type}
            >
              <Field
                label={
                  <span className="inline-flex w-full items-baseline justify-between gap-2">
                    <span>{field.label}</span>
                    <span className="cos-tabular text-xs font-normal text-ink-muted">
                      {field.formattedPriceDelta}
                    </span>
                  </span>
                }
                required={field.required}
                description={
                  <span className="inline-flex w-full flex-wrap items-baseline justify-between gap-2">
                    <span>{ruleText}</span>
                    <span className="cos-tabular text-ink-subtle">
                      {currentCount}/{limit}
                    </span>
                  </span>
                }
                error={error}
              >
                <Input
                  type="text"
                  inputMode={field.type === "NUMBER" ? "numeric" : "text"}
                  autoComplete="off"
                  spellCheck={false}
                  value={value}
                  placeholder={
                    field.type === "NUMBER"
                      ? `e.g. ${"0".repeat(Math.max(1, field.minDigits))}`
                      : undefined
                  }
                  onChange={(event) => onChangeField(field.addonId, event.target.value)}
                  onBlur={() => onBlurField?.(field.addonId)}
                />
              </Field>
            </div>
          );
        })}
      </div>

      {onVerifyServer && canVerifyServer ? (
        <div className="pt-1">
          <Button
            type="button"
            variant="outline"
            size="sm"
            onClick={onVerifyServer}
            disabled={verifying}
            data-slot="customization-verify-button"
          >
            {verifying ? "Checking configuration…" : "Verify pricing & rules"}
          </Button>
        </div>
      ) : null}
    </section>
  );
}
