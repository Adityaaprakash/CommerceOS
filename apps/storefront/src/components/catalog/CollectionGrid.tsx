import { Grid } from "@commerceos/ui";
import type { StorefrontCollectionCardModel } from "../../lib/storefront/content-types";
import { StorefrontEmptyCatalogState } from "../storefront/StorefrontStates";
import { CollectionCard } from "./CollectionCard";

export interface CollectionGridProps {
  readonly collections: readonly StorefrontCollectionCardModel[];
  readonly emptyTitle?: string;
  readonly emptyDescription?: string;
  readonly emptyActionLabel?: string;
  readonly emptyActionHref?: string;
}

export function CollectionGrid({
  collections,
  emptyTitle = "No collections published yet",
  emptyDescription = "Curated collections will appear here once published by this merchant.",
  emptyActionLabel,
  emptyActionHref,
}: CollectionGridProps) {
  if (collections.length === 0) {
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
    <Grid
      columns={collections.length === 1 ? 2 : collections.length === 2 ? 2 : 3}
      gap="md"
      data-slot="collection-grid"
    >
      {collections.map((collection) => (
        <CollectionCard key={collection.id} collection={collection} />
      ))}
    </Grid>
  );
}
