import type { InventoryItemResponse } from "@commerceos/api-client";

const timestampFormatter = new Intl.DateTimeFormat("en-IN", {
  day: "2-digit",
  month: "short",
  year: "numeric",
  hour: "2-digit",
  minute: "2-digit",
  timeZoneName: "short",
});

export const INVENTORY_PAGE_SIZE_OPTIONS = [10, 20, 50] as const;

export function formatInventoryTimestamp(iso: string | null | undefined): string {
  if (!iso) return "—";
  const date = new Date(iso);
  return Number.isNaN(date.getTime()) ? "—" : timestampFormatter.format(date);
}

export function inventoryStatus(item: InventoryItemResponse): {
  readonly label: string;
  readonly tone: "success" | "warning" | "danger" | "neutral";
} {
  const available = item.available ?? 0;
  if (available <= 0) return { label: "Unavailable", tone: "danger" };
  if (item.lowStock) return { label: "Low stock", tone: "warning" };
  return { label: "Available", tone: "success" };
}

export function matchesInventoryText(item: InventoryItemResponse, rawQuery: string): boolean {
  const query = rawQuery.trim().toLocaleLowerCase();
  if (!query) return true;
  return [item.productTitle, item.sku, item.locationName, item.locationCode]
    .filter((value): value is string => Boolean(value))
    .some((value) => value.toLocaleLowerCase().includes(query));
}
