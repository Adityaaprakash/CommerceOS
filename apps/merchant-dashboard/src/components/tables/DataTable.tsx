import * as React from "react";
import { Search } from "lucide-react";
import { cn, formatMinorCurrency, Input, PaginationControls, Skeleton } from "@commerceos/ui";

export interface DataTableToolbarProps {
  readonly searchValue?: string;
  readonly onSearchChange?: (value: string) => void;
  readonly searchPlaceholder?: string;
  readonly searchLabel?: string;
  readonly filterSlot?: React.ReactNode;
  readonly actionSlot?: React.ReactNode;
  readonly className?: string;
}

export function DataTableToolbar({
  searchValue,
  onSearchChange,
  searchPlaceholder = "Search records…",
  searchLabel = "Search table",
  filterSlot,
  actionSlot,
  className,
}: DataTableToolbarProps) {
  const inputId = React.useId();

  return (
    <div
      data-slot="data-table-toolbar"
      className={cn(
        "flex flex-col gap-3 border-b border-border px-4 py-3 sm:flex-row sm:items-center sm:justify-between",
        className,
      )}
    >
      <div className="flex min-w-0 flex-1 flex-wrap items-center gap-2">
        {onSearchChange ? (
          <div className="relative w-full basis-full sm:min-w-[220px] sm:flex-1 sm:basis-auto sm:max-w-xs">
            <label htmlFor={inputId} className="sr-only">
              {searchLabel}
            </label>
            <Search
              className="pointer-events-none absolute top-1/2 left-3 h-4 w-4 -translate-y-1/2 text-ink-muted"
              aria-hidden="true"
            />
            <Input
              id={inputId}
              type="search"
              value={searchValue ?? ""}
              onChange={(event) => onSearchChange(event.target.value)}
              placeholder={searchPlaceholder}
              className="min-h-10 pl-9"
            />
          </div>
        ) : null}
        {filterSlot}
      </div>
      {actionSlot ? (
        <div className="flex shrink-0 flex-wrap items-center gap-2">{actionSlot}</div>
      ) : null}
    </div>
  );
}

export interface DataTableContainerProps {
  readonly caption: string;
  readonly toolbar?: React.ReactNode;
  readonly pagination?: {
    readonly hasPrevious: boolean;
    readonly hasNext: boolean;
    readonly onPrevious: () => void;
    readonly onNext: () => void;
    readonly pageLabel?: string;
  };
  readonly children: React.ReactNode;
  readonly className?: string;
}

export function DataTableContainer({
  caption,
  toolbar,
  pagination,
  children,
  className,
}: DataTableContainerProps) {
  return (
    <div
      data-slot="data-table"
      className={cn(
        "min-w-0 overflow-hidden rounded-[8px] border border-border bg-surface",
        className,
      )}
    >
      {toolbar}
      <div
        className="w-full overflow-x-auto focus-visible:outline-2 focus-visible:outline-offset-[-2px] focus-visible:outline-focus"
        role="region"
        aria-label={`${caption} scroll area`}
        tabIndex={0}
      >
        <table className="w-full border-collapse text-left text-sm">
          <caption className="sr-only">{caption}</caption>
          {children}
        </table>
      </div>
      {pagination ? (
        <div className="border-t border-border px-4 py-3">
          <PaginationControls
            hasPrevious={pagination.hasPrevious}
            hasNext={pagination.hasNext}
            onPrevious={pagination.onPrevious}
            onNext={pagination.onNext}
            pageLabel={pagination.pageLabel}
          />
        </div>
      ) : null}
    </div>
  );
}

export function DataTableHeaderCell({
  children,
  align = "left",
  className,
}: {
  readonly children: React.ReactNode;
  readonly align?: "left" | "right";
  readonly className?: string;
}) {
  return (
    <th
      scope="col"
      className={cn(
        "whitespace-nowrap border-b border-border bg-surface-subtle px-4 py-2.5 text-xs font-semibold uppercase tracking-[0.04em] text-ink-muted",
        align === "right" && "text-right",
        className,
      )}
    >
      {children}
    </th>
  );
}

export function DataTableLoadingRows({
  columns,
  rows = 4,
}: {
  readonly columns: number;
  readonly rows?: number;
}) {
  return (
    <tbody>
      {Array.from({ length: rows }).map((_, rowIdx) => (
        <tr key={rowIdx} className="border-b border-border last:border-b-0">
          {Array.from({ length: columns }).map((__, colIdx) => (
            <td key={colIdx} className="px-4 py-3">
              <Skeleton className="h-4 w-full max-w-[160px]" />
            </td>
          ))}
        </tr>
      ))}
    </tbody>
  );
}

export function DataTableEmptyRow({
  colSpan,
  title = "No records found",
  description = "Adjust filters or check back when records are available.",
}: {
  readonly colSpan: number;
  readonly title?: string;
  readonly description?: string;
}) {
  return (
    <tbody>
      <tr>
        <td colSpan={colSpan} className="px-4 py-10 text-center">
          <p className="text-sm font-medium text-ink">{title}</p>
          <p className="mt-1 text-xs text-ink-muted">{description}</p>
        </td>
      </tr>
    </tbody>
  );
}

export function MoneyCell({
  amountMinor,
  className,
}: {
  readonly amountMinor: number;
  readonly className?: string;
}) {
  return (
    <span className={cn("cos-tabular whitespace-nowrap font-medium text-ink", className)}>
      {formatMinorCurrency(amountMinor, "INR")}
    </span>
  );
}

export function QuantityCell({
  value,
  className,
}: {
  readonly value: number;
  readonly className?: string;
}) {
  return <span className={cn("cos-tabular whitespace-nowrap text-ink", className)}>{value}</span>;
}
