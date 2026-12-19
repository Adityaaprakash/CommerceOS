import { Grid } from "@commerceos/ui";
import type { StorefrontProductCardModel } from "../../lib/storefront/content-types";
import { StorefrontEmptyCatalogState } from "../storefront/StorefrontStates";
import { ProductCard } from "./ProductCard";

export interface ProductGridProps {
  readonly products: readonly StorefrontProductCardModel[];
  readonly emptyTitle?: string;
  readonly emptyDescription?: string;
  readonly emptyActionLabel?: string;
  readonly emptyActionHref?: string;
  readonly prioritizeFirstRow?: boolean;
  readonly className?: string;
}

export function ProductGrid({
  products,
  emptyTitle = "No published products yet",
  emptyDescription = "Published items from this merchant will appear here once active.",
  emptyActionLabel,
  emptyActionHref,
  prioritizeFirstRow = false,
  className,
}: ProductGridProps) {
  if (products.length === 0) {
    return (
      <StorefrontEmptyCatalogState
        title={emptyTitle}
        description={emptyDescription}
        actionLabel={emptyActionLabel}
        actionHref={emptyActionHref}
      />
    );
  }

  return (
    <Grid columns="commerce" gap="md" className={className} data-slot="product-grid">
      {products.map((product, index) => (
        <ProductCard
          key={product.id}
          product={product}
          priorityImage={prioritizeFirstRow && index < 2}
        />
      ))}
    </Grid>
  );
}
