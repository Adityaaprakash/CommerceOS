import type { ProductStatus } from "@commerceos/api-client";
import { Badge } from "@commerceos/ui";
import { formatProductStatusLabel } from "../catalog-format";

function resolveTone(status: ProductStatus | undefined): "neutral" | "success" | "warning" {
  switch (status) {
    case "PUBLISHED":
      return "success";
    case "ARCHIVED":
      return "warning";
    case "DRAFT":
    default:
      return "neutral";
  }
}

export function ProductStatusBadge({ status }: { readonly status: ProductStatus | undefined }) {
  return <Badge tone={resolveTone(status)}>{formatProductStatusLabel(status)}</Badge>;
}
