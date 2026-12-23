import type { ProductStatus, ProductTaxClass } from "@commerceos/api-client";

export const PRODUCT_STATUS_OPTIONS: readonly {
  readonly value: ProductStatus;
  readonly label: string;
}[] = [
  { value: "DRAFT", label: "Draft" },
  { value: "PUBLISHED", label: "Published" },
  { value: "ARCHIVED", label: "Archived" },
];

export const PRODUCT_TAX_CLASS_OPTIONS: readonly {
  readonly value: ProductTaxClass;
  readonly label: string;
}[] = [
  { value: "STANDARD", label: "Standard" },
  { value: "REDUCED", label: "Reduced" },
  { value: "EXEMPT", label: "Exempt" },
  { value: "ZERO_RATED", label: "Zero-rated" },
];

export const PRODUCT_PAGE_SIZE_OPTIONS = [10, 20, 50] as const;

export function formatProductStatusLabel(status: ProductStatus | undefined): string {
  switch (status) {
    case "DRAFT":
      return "Draft";
    case "PUBLISHED":
      return "Published";
    case "ARCHIVED":
      return "Archived";
    default:
      return "Unknown";
  }
}

export function formatTaxClassLabel(taxClass: ProductTaxClass | null | undefined): string {
  switch (taxClass) {
    case "STANDARD":
      return "Standard";
    case "REDUCED":
      return "Reduced";
    case "EXEMPT":
      return "Exempt";
    case "ZERO_RATED":
      return "Zero-rated";
    default:
      return "Unset";
  }
}

const dateFormatter = new Intl.DateTimeFormat("en-IN", {
  day: "2-digit",
  month: "short",
  year: "numeric",
  hour: "2-digit",
  minute: "2-digit",
});

export function formatCatalogTimestamp(iso: string | null | undefined): string {
  if (!iso) {
    return "—";
  }
  const date = new Date(iso);
  if (Number.isNaN(date.getTime())) {
    return "—";
  }
  return dateFormatter.format(date);
}

export function isProductStatusFilter(value: string | null): value is ProductStatus {
  return value === "DRAFT" || value === "PUBLISHED" || value === "ARCHIVED";
}
