import { type FormEvent, useState } from "react";
import type {
  CreateProductRequest,
  ProductResponse,
  ProductTaxClass,
  UpdateProductRequest,
} from "@commerceos/api-client";
import { Alert, Button, Checkbox, Field, Input, Select, Textarea } from "@commerceos/ui";
import { PRODUCT_TAX_CLASS_OPTIONS } from "../catalog-format";
import {
  isValidCountryCode,
  isValidHsnCode,
  isValidSlug,
  slugifyCatalogTitle,
} from "../validation/catalog-validation";

export interface ProductMetadataFormProps {
  readonly mode: "create" | "edit";
  readonly product?: ProductResponse;
  readonly readOnly: boolean;
  readonly saving: boolean;
  readonly serverFieldErrors?: Readonly<Record<string, string>>;
  readonly onDirtyChange?: (dirty: boolean) => void;
  readonly onSubmitCreate?: (payload: CreateProductRequest) => void;
  readonly onSubmitUpdate?: (payload: UpdateProductRequest) => void;
}

interface FormValues {
  readonly title: string;
  readonly slug: string;
  readonly description: string;
  readonly taxClass: ProductTaxClass | "";
  readonly hsnCode: string;
  readonly countryOfOrigin: string;
  readonly codAllowed: boolean;
}

function initialValues(product?: ProductResponse): FormValues {
  return {
    title: product?.title ?? "",
    slug: product?.slug ?? "",
    description: product?.description ?? "",
    taxClass: product?.taxClass ?? "",
    hsnCode: product?.hsnCode ?? "",
    countryOfOrigin: product?.countryOfOrigin ?? "",
    codAllowed: Boolean(product?.codAllowed),
  };
}

export function ProductMetadataForm({
  mode,
  product,
  readOnly,
  saving,
  serverFieldErrors,
  onDirtyChange,
  onSubmitCreate,
  onSubmitUpdate,
}: ProductMetadataFormProps) {
  const baseline = initialValues(product);
  const [values, setValues] = useState<FormValues>(baseline);
  const [autoSlug, setAutoSlug] = useState(mode === "create");
  const [localErrors, setLocalErrors] = useState<Record<string, string>>({});

  const isPublished = product?.status === "PUBLISHED";
  const isArchived = product?.status === "ARCHIVED";
  const fieldsDisabled = readOnly || isArchived || saving;

  function computeDirty(next: FormValues): boolean {
    return (
      next.title !== baseline.title ||
      next.slug !== baseline.slug ||
      next.description !== baseline.description ||
      next.taxClass !== baseline.taxClass ||
      next.hsnCode !== baseline.hsnCode ||
      next.countryOfOrigin !== baseline.countryOfOrigin ||
      next.codAllowed !== baseline.codAllowed
    );
  }

  function updateField<K extends keyof FormValues>(key: K, value: FormValues[K]) {
    setValues((prev) => {
      const next =
        key === "title" && autoSlug && mode === "create"
          ? { ...prev, title: value as string, slug: slugifyCatalogTitle(value as string) }
          : { ...prev, [key]: value };
      onDirtyChange?.(computeDirty(next));
      return next;
    });
    setLocalErrors((prev) => {
      if (!(key in prev)) return prev;
      const copy = { ...prev };
      delete copy[key];
      return copy;
    });
  }

  function handleSubmit(event: FormEvent) {
    event.preventDefault();
    if (fieldsDisabled) return;

    const errors: Record<string, string> = {};
    if (!values.title.trim()) {
      errors.title = "Product title is required.";
    } else if (values.title.trim().length > 200) {
      errors.title = "Title must not exceed 200 characters.";
    }
    if (!isValidSlug(values.slug)) {
      errors.slug =
        "Slug must be 2–160 characters using lowercase letters, digits, and single hyphens.";
    }
    if (values.description.length > 10_000) {
      errors.description = "Description must not exceed 10,000 characters.";
    }
    if (!isValidHsnCode(values.hsnCode)) {
      errors.hsnCode = "HSN code must be 4, 6, or 8 digits (leading zeros preserved).";
    }
    if (!isValidCountryCode(values.countryOfOrigin)) {
      errors.countryOfOrigin = "Country of origin must be a 2-letter ISO code (e.g., IN).";
    }

    if (Object.keys(errors).length > 0) {
      setLocalErrors(errors);
      return;
    }
    setLocalErrors({});

    const trimmedDesc = values.description.trim();
    const trimmedHsn = values.hsnCode.trim();
    const trimmedCountry = values.countryOfOrigin.trim().toUpperCase();

    if (mode === "create") {
      const payload: CreateProductRequest = {
        title: values.title.trim(),
        slug: values.slug.trim().toLowerCase(),
        ...(trimmedDesc ? { description: trimmedDesc } : {}),
        ...(values.taxClass ? { taxClass: values.taxClass } : {}),
        ...(trimmedHsn ? { hsnCode: trimmedHsn } : {}),
        ...(trimmedCountry ? { countryOfOrigin: trimmedCountry } : {}),
        codAllowed: values.codAllowed,
      };
      onSubmitCreate?.(payload);
      return;
    }

    const patch: UpdateProductRequest = {
      title: values.title.trim(),
      ...(!isPublished ? { slug: values.slug.trim().toLowerCase() } : {}),
      ...(trimmedDesc
        ? { description: trimmedDesc }
        : product?.description
          ? { clearDescription: true }
          : {}),
      ...(values.taxClass ? { taxClass: values.taxClass } : {}),
      ...(trimmedHsn ? { hsnCode: trimmedHsn } : product?.hsnCode ? { clearHsnCode: true } : {}),
      ...(trimmedCountry ? { countryOfOrigin: trimmedCountry } : {}),
      codAllowed: values.codAllowed,
    };
    onSubmitUpdate?.(patch);
  }

  const fieldError = (key: string) => localErrors[key] ?? serverFieldErrors?.[key];

  return (
    <form onSubmit={handleSubmit} className="space-y-5" noValidate>
      {isArchived ? (
        <Alert tone="warning" title="Archived product">
          Archived products are read-only to preserve historical order and catalog metadata.
        </Alert>
      ) : null}

      {isPublished ? (
        <Alert tone="info" title="Published product rules">
          The URL slug is locked after publication. Tax class, country of origin, HSN (when
          applicable), active variants, and approved images must remain valid.
        </Alert>
      ) : null}

      <div className="grid gap-4 md:grid-cols-2">
        <Field label="Product title" required error={fieldError("title")}>
          <Input
            value={values.title}
            disabled={fieldsDisabled}
            maxLength={200}
            onChange={(e) => updateField("title", e.target.value)}
            placeholder="e.g., Studio Cotton Crewneck"
          />
        </Field>

        <Field
          label="URL slug"
          required
          description={
            isPublished
              ? "Locked after publication."
              : "Lowercase letters, digits, and single hyphens."
          }
          error={fieldError("slug")}
        >
          <Input
            value={values.slug}
            disabled={fieldsDisabled || isPublished}
            maxLength={160}
            onChange={(e) => {
              setAutoSlug(false);
              updateField("slug", e.target.value.toLowerCase());
            }}
            placeholder="e.g., studio-cotton-crewneck"
          />
        </Field>
      </div>

      <Field
        label="Description"
        description="Plain text description (up to 10,000 characters). No HTML is rendered on the storefront."
        error={fieldError("description")}
      >
        <Textarea
          rows={5}
          value={values.description}
          disabled={fieldsDisabled}
          maxLength={10_000}
          onChange={(e) => updateField("description", e.target.value)}
          placeholder="Describe materials, care instructions, dimensions, or fit details…"
        />
      </Field>

      <div className="grid gap-4 md:grid-cols-3">
        <Field
          label="Tax class"
          description="Used by backend GST tax rules."
          error={fieldError("taxClass")}
        >
          <Select
            value={values.taxClass}
            disabled={fieldsDisabled}
            onChange={(e) => updateField("taxClass", e.target.value as ProductTaxClass | "")}
          >
            <option value="">Select tax class…</option>
            {PRODUCT_TAX_CLASS_OPTIONS.map((opt) => (
              <option key={opt.value} value={opt.value}>
                {opt.label}
              </option>
            ))}
          </Select>
        </Field>

        <Field
          label="HSN code"
          description="4, 6, or 8 digits (leading zeros kept)."
          error={fieldError("hsnCode")}
        >
          <Input
            value={values.hsnCode}
            disabled={fieldsDisabled}
            inputMode="numeric"
            maxLength={8}
            onChange={(e) => updateField("hsnCode", e.target.value)}
            placeholder="e.g., 61091000"
          />
        </Field>

        <Field
          label="Country of origin"
          description="ISO 3166-1 alpha-2 code."
          error={fieldError("countryOfOrigin")}
        >
          <Input
            value={values.countryOfOrigin}
            disabled={fieldsDisabled}
            maxLength={2}
            onChange={(e) => updateField("countryOfOrigin", e.target.value.toUpperCase())}
            placeholder="e.g., IN"
          />
        </Field>
      </div>

      <Checkbox
        checked={values.codAllowed}
        disabled={fieldsDisabled}
        onChange={(e) => updateField("codAllowed", e.target.checked)}
        label="Allow Cash on Delivery (COD)"
        description="Store-level COD eligibility rules and maximum order limits still apply at checkout."
      />

      {!readOnly && !isArchived ? (
        <div className="flex flex-wrap items-center justify-end gap-2 border-t border-border pt-4">
          <Button
            type="button"
            variant="outline"
            disabled={saving || !computeDirty(values)}
            onClick={() => {
              setValues(baseline);
              setLocalErrors({});
              onDirtyChange?.(false);
            }}
          >
            Reset changes
          </Button>
          <Button type="submit" variant="primary" loading={saving}>
            {mode === "create" ? "Create draft product" : "Save details"}
          </Button>
        </div>
      ) : null}
    </form>
  );
}
