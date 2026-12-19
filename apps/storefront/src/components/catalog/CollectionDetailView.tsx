import Link from "next/link";
import {
  Alert,
  Breadcrumb,
  Button,
  Container,
  EmptyState,
  ErrorState,
  Heading,
  Inline,
  Section,
  Stack,
  Text,
} from "@commerceos/ui";
import {
  applyCatalogFilterPatch,
  type CatalogFacetModel,
  clearAllCatalogFilters,
  EMPTY_CATALOG_FACETS,
  withCatalogCursor,
} from "../../lib/storefront/catalog-filters";
import {
  type CatalogDiscoveryState,
  type CatalogInvalidParamNotice,
  EMPTY_CATALOG_STATE,
} from "../../lib/storefront/catalog-state";
import { buildCatalogHref } from "../../lib/storefront/catalog-url";
import type {
  StorefrontCollectionCardModel,
  StorefrontProductCardModel,
} from "../../lib/storefront/content-types";
import { CatalogDiscoveryShell } from "./CatalogDiscoveryShell";
import { ProductGrid } from "./ProductGrid";

export interface CollectionDetailViewProps {
  readonly collection: StorefrontCollectionCardModel;
  readonly products: readonly StorefrontProductCardModel[];
  readonly state?: CatalogDiscoveryState;
  readonly facets?: CatalogFacetModel;
  readonly status?: "OK" | "INVALID_QUERY" | "RATE_LIMITED";
  readonly errorReason?: "INVALID_CURSOR" | "INVALID_FILTERS";
  readonly errorMessage?: string;
  readonly retryAfterSeconds?: number;
  readonly invalidParams?: readonly CatalogInvalidParamNotice[];
  readonly hasActiveCursor?: boolean;
  readonly nextCursor?: string | null;
  readonly hasMore?: boolean;
}

function hasCollectionSubFilters(state: CatalogDiscoveryState): boolean {
  return Boolean(
    state.q ||
    state.category ||
    state.attrs.length > 0 ||
    state.minPricePaise !== null ||
    state.maxPricePaise !== null,
  );
}

export function CollectionDetailView({
  collection,
  products,
  state,
  facets = EMPTY_CATALOG_FACETS,
  status = "OK",
  errorReason,
  errorMessage,
  retryAfterSeconds,
  invalidParams = [],
  hasActiveCursor,
  nextCursor = null,
  hasMore = false,
}: CollectionDetailViewProps) {
  const collectionBaseHref = `/collections/${encodeURIComponent(collection.slug)}`;
  const effectiveState: CatalogDiscoveryState = state ?? {
    ...EMPTY_CATALOG_STATE,
    collection: collection.slug,
  };
  const activeCursor = hasActiveCursor ?? Boolean(effectiveState.cursor);
  const filtered = hasCollectionSubFilters(effectiveState);
  const firstPageHref = buildCatalogHref(
    collectionBaseHref,
    applyCatalogFilterPatch(effectiveState, {}),
    { lockedCollectionSlug: collection.slug },
  );
  const clearedHref = buildCatalogHref(
    collectionBaseHref,
    clearAllCatalogFilters(effectiveState, {
      lockedCollectionSlug: collection.slug,
    }),
    { lockedCollectionSlug: collection.slug },
  );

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

          {invalidParams.length > 0 ? (
            <Alert tone="warning" title="Some catalog URL parameters were adjusted">
              {invalidParams[0]?.message ??
                "Unsupported or invalid parameters were ignored to preserve safe collection results."}
            </Alert>
          ) : null}

          {status === "RATE_LIMITED" ? (
            <ErrorState
              title="Too many catalog requests"
              description={
                retryAfterSeconds !== undefined
                  ? `Please wait about ${retryAfterSeconds} seconds before loading this collection again.`
                  : (errorMessage ?? "Please wait a moment and try loading this page again.")
              }
              action={
                <Button asChild variant="outline">
                  <Link href={firstPageHref} prefetch={false}>
                    Try again
                  </Link>
                </Button>
              }
            />
          ) : (
            <CatalogDiscoveryShell
              basePath={collectionBaseHref}
              state={effectiveState}
              facets={facets}
              lockedCollectionSlug={collection.slug}
              resultSummary={
                status === "OK"
                  ? products.length === 0
                    ? "0 items shown"
                    : hasMore
                      ? `Showing ${products.length} items · More available`
                      : `Showing ${products.length} item${products.length === 1 ? "" : "s"}`
                  : undefined
              }
            >
              {status === "INVALID_QUERY" ? (
                <EmptyState
                  title={
                    errorReason === "INVALID_CURSOR"
                      ? "Collection page link expired or invalid"
                      : "Invalid collection filters"
                  }
                  description={
                    errorMessage ??
                    (errorReason === "INVALID_CURSOR"
                      ? "This pagination token no longer matches the active collection filters."
                      : "One or more filter criteria are not supported for this collection.")
                  }
                  action={
                    <Inline gap="sm">
                      <Button asChild variant="primary">
                        <Link
                          href={errorReason === "INVALID_CURSOR" ? firstPageHref : clearedHref}
                          prefetch={false}
                        >
                          {errorReason === "INVALID_CURSOR"
                            ? "Return to first page"
                            : "Reset filters"}
                        </Link>
                      </Button>
                    </Inline>
                  }
                />
              ) : products.length === 0 ? (
                <ProductGrid
                  products={[]}
                  emptyTitle={
                    filtered
                      ? "No matching products in this collection"
                      : "No published products in this collection yet"
                  }
                  emptyDescription={
                    filtered
                      ? "No published products in this collection matched the active filters."
                      : "Published items assigned to this collection will appear here once active."
                  }
                  emptyActionLabel={filtered ? "Clear filters" : "Browse all collections"}
                  emptyActionHref={filtered ? clearedHref : "/collections"}
                />
              ) : (
                <>
                  <ProductGrid
                    products={products}
                    prioritizeFirstRow
                    className="lg:grid-cols-3 xl:grid-cols-4"
                  />

                  {activeCursor || (hasMore && nextCursor) ? (
                    <Inline
                      gap="sm"
                      justify="between"
                      className="mt-6 border-t border-border pt-6"
                      data-slot="catalog-pagination"
                    >
                      <div>
                        {activeCursor ? (
                          <Button asChild variant="outline">
                            <Link href={firstPageHref} prefetch={false}>
                              First page
                            </Link>
                          </Button>
                        ) : null}
                      </div>
                      <div>
                        {hasMore && nextCursor ? (
                          <Button asChild variant="outline">
                            <Link
                              href={buildCatalogHref(
                                collectionBaseHref,
                                withCatalogCursor(effectiveState, nextCursor),
                                { lockedCollectionSlug: collection.slug },
                              )}
                              prefetch={false}
                            >
                              Load more items
                            </Link>
                          </Button>
                        ) : null}
                      </div>
                    </Inline>
                  ) : null}
                </>
              )}
            </CatalogDiscoveryShell>
          )}
        </Stack>
      </Container>
    </Section>
  );
}
