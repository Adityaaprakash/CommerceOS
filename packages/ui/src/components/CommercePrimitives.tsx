import * as React from "react";
import { ChevronLeft, ChevronRight, ImageOff } from "lucide-react";
import { cn } from "../lib/cn";
import { Badge } from "./Badge";
import { Button } from "./Button";

const inrFormatter = new Intl.NumberFormat("en-IN", {
  style: "currency",
  currency: "INR",
  minimumFractionDigits: 2,
  maximumFractionDigits: 2,
});

export function formatMinorCurrency(amountMinor: number, currency: "INR" = "INR"): string {
  if (!Number.isSafeInteger(amountMinor) || amountMinor < 0) {
    throw new RangeError("amountMinor must be a non-negative safe integer");
  }
  if (currency !== "INR") {
    throw new RangeError(`Unsupported currency: ${currency}`);
  }
  const rupees = Math.floor(amountMinor / 100);
  const paise = amountMinor % 100;
  // Format rupees cleanly in en-IN grouping without float drift for large safe integers
  const formattedWhole = inrFormatter.format(rupees + paise / 100);
  return formattedWhole;
}

export interface PriceDisplayProps {
  readonly amountMinor: number;
  readonly compareAtMinor?: number | null;
  readonly currency?: "INR";
  readonly taxNote?: string;
  readonly className?: string;
}

export function PriceDisplay({
  amountMinor,
  compareAtMinor,
  currency = "INR",
  taxNote,
  className,
}: PriceDisplayProps): React.JSX.Element {
  const formattedPrice = formatMinorCurrency(amountMinor, currency);
  const showCompareAt =
    typeof compareAtMinor === "number" &&
    Number.isSafeInteger(compareAtMinor) &&
    compareAtMinor > amountMinor;

  return (
    <div
      data-slot="price-display"
      className={cn("inline-flex flex-wrap items-baseline gap-2", className)}
    >
      <span className="cos-tabular text-base font-semibold text-ink">{formattedPrice}</span>
      {showCompareAt ? (
        <span className="cos-tabular text-sm text-ink-muted line-through">
          <span className="sr-only">Original price: </span>
          {formatMinorCurrency(compareAtMinor, currency)}
        </span>
      ) : null}
      {taxNote ? <span className="text-xs text-ink-subtle">{taxNote}</span> : null}
    </div>
  );
}

export interface MediaFrameProps {
  readonly src?: string | null;
  readonly alt: string;
  readonly ratio?: "4/5" | "1/1" | "16/9";
  readonly loading?: "eager" | "lazy";
  readonly fetchPriority?: "high" | "low" | "auto";
  readonly decoding?: "async" | "sync" | "auto";
  readonly className?: string;
}

const ratioMap = {
  "4/5": "aspect-[4/5]",
  "1/1": "aspect-square",
  "16/9": "aspect-video",
} as const;

export function MediaFrame({
  src,
  alt,
  ratio = "4/5",
  loading = "lazy",
  fetchPriority,
  decoding,
  className,
}: MediaFrameProps): React.JSX.Element {
  return (
    <div
      data-slot="media-frame"
      className={cn(
        "relative w-full overflow-hidden rounded-[8px] border border-border bg-surface-subtle",
        ratioMap[ratio],
        className,
      )}
    >
      {src ? (
        <img
          src={src}
          alt={alt}
          loading={loading}
          fetchPriority={fetchPriority}
          decoding={decoding ?? (loading === "lazy" ? "async" : "auto")}
          className="h-full w-full object-cover"
        />
      ) : (
        <div
          className="flex h-full w-full flex-col items-center justify-center gap-2 p-4 text-center text-ink-muted"
          role="img"
          aria-label={alt}
        >
          <ImageOff className="h-6 w-6 shrink-0" aria-hidden="true" />
          <span className="text-xs">Image unavailable</span>
        </div>
      )}
    </div>
  );
}

export interface BreadcrumbItem {
  readonly label: string;
  readonly href?: string;
}

export interface BreadcrumbProps {
  readonly items: readonly BreadcrumbItem[];
  readonly className?: string;
}

export function Breadcrumb({ items, className }: BreadcrumbProps): React.JSX.Element {
  return (
    <nav data-slot="breadcrumb" aria-label="Breadcrumb" className={cn("min-w-0", className)}>
      <ol className="flex flex-wrap items-center gap-1.5 text-xs text-ink-muted">
        {items.map((item, idx) => {
          const isLast = idx === items.length - 1;
          return (
            <li key={`${item.label}-${idx}`} className="inline-flex items-center gap-1.5">
              {idx > 0 ? <span aria-hidden="true">/</span> : null}
              {item.href && !isLast ? (
                <a
                  href={item.href}
                  className="underline-offset-4 hover:text-ink hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
                >
                  {item.label}
                </a>
              ) : (
                <span
                  aria-current={isLast ? "page" : undefined}
                  className={cn(isLast && "font-medium text-ink")}
                >
                  {item.label}
                </span>
              )}
            </li>
          );
        })}
      </ol>
    </nav>
  );
}

export type AvailabilityState = "IN_STOCK" | "LOW_STOCK" | "OUT_OF_STOCK";

const AVAILABILITY_META: Record<
  AvailabilityState,
  { readonly label: string; readonly tone: "success" | "warning" | "danger" }
> = {
  IN_STOCK: { label: "In stock", tone: "success" },
  LOW_STOCK: { label: "Low stock", tone: "warning" },
  OUT_OF_STOCK: { label: "Out of stock", tone: "danger" },
};

export interface AvailabilityBadgeProps {
  readonly state: AvailabilityState;
  readonly labelOverride?: string;
  readonly className?: string;
}

export function AvailabilityBadge({
  state,
  labelOverride,
  className,
}: AvailabilityBadgeProps): React.JSX.Element {
  const meta = AVAILABILITY_META[state];
  return (
    <Badge tone={meta.tone} className={className}>
      {labelOverride ?? meta.label}
    </Badge>
  );
}

export interface PaginationControlsProps {
  readonly hasPrevious: boolean;
  readonly hasNext: boolean;
  readonly onPrevious: () => void;
  readonly onNext: () => void;
  readonly pageLabel?: string;
  readonly className?: string;
}

export function PaginationControls({
  hasPrevious,
  hasNext,
  onPrevious,
  onNext,
  pageLabel,
  className,
}: PaginationControlsProps): React.JSX.Element {
  return (
    <nav
      data-slot="pagination"
      aria-label="Pagination"
      className={cn("flex flex-wrap items-center justify-between gap-3", className)}
    >
      <Button variant="outline" disabled={!hasPrevious} onClick={onPrevious}>
        <ChevronLeft className="h-4 w-4" aria-hidden="true" />
        <span>Previous</span>
      </Button>
      {pageLabel ? <span className="text-sm text-ink-muted">{pageLabel}</span> : null}
      <Button variant="outline" disabled={!hasNext} onClick={onNext}>
        <span>Next</span>
        <ChevronRight className="h-4 w-4" aria-hidden="true" />
      </Button>
    </nav>
  );
}
