import Link from "next/link";
import {
  Breadcrumb,
  Button,
  Container,
  Heading,
  Inline,
  Section,
  Stack,
  Text,
} from "@commerceos/ui";
import type {
  StorefrontCollectionCardModel,
  StorefrontProductCardModel,
} from "../../lib/storefront/content-types";
import { ProductGrid } from "./ProductGrid";

export interface CollectionDetailViewProps {
  readonly collection: StorefrontCollectionCardModel;
  readonly products: readonly StorefrontProductCardModel[];
  readonly hasActiveCursor?: boolean;
  readonly nextCursor?: string | null;
  readonly hasMore?: boolean;
}

export function CollectionDetailView({
  collection,
  products,
  hasActiveCursor = false,
  nextCursor = null,
  hasMore = false,
}: CollectionDetailViewProps) {
  const collectionBaseHref = `/collections/${encodeURIComponent(collection.slug)}`;

  return (
    <Section spacing="md" data-slot="collection-detail-view">
      <Container>
        <Stack gap="lg">
          <Breadcrumb
            items={[
              { label: "Home", href: "/" },
              { label: "Collections", href: "/collections" },
              { label: collection.title },
            ]}
          />

          <Stack gap="sm" className="max-w-3xl border-b border-border pb-6">
            <Heading as="h1" variant="page" className="break-words">
              {collection.title}
            </Heading>
            {collection.description ? (
              <Text variant="muted" className="max-w-prose">
                {collection.description}
              </Text>
            ) : null}
          </Stack>

          <ProductGrid
            products={products}
            emptyTitle="No published products in this collection yet"
            emptyDescription="Published items assigned to this collection will appear here once active."
            emptyActionLabel="Browse all collections"
            emptyActionHref="/collections"
            prioritizeFirstRow
          />

          {hasActiveCursor || (hasMore && nextCursor) ? (
            <Inline gap="sm" justify="between" className="border-t border-border pt-6">
              <div>
                {hasActiveCursor ? (
                  <Button asChild variant="outline">
                    <Link href={collectionBaseHref} prefetch={false}>
                      First page
                    </Link>
                  </Button>
                ) : null}
              </div>
              <div>
                {hasMore && nextCursor ? (
                  <Button asChild variant="outline">
                    <Link
                      href={`${collectionBaseHref}?cursor=${encodeURIComponent(nextCursor)}`}
                      prefetch={false}
                    >
                      Load more items
                    </Link>
                  </Button>
                ) : null}
              </div>
            </Inline>
          ) : null}
        </Stack>
      </Container>
    </Section>
  );
}
