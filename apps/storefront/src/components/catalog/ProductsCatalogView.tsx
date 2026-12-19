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
import type {
  CatalogDiscoveryState,
  CatalogInvalidParamNotice,
} from "../../lib/storefront/catalog-state";
import { buildCatalogHref } from "../../lib/storefront/catalog-url";
import type { StorefrontProductCardModel } from "../../lib/storefront/content-types";
import { CatalogDiscoveryShell } from "./CatalogDiscoveryShell";
import { ProductGrid } from "./ProductGrid";

export interface ProductsCatalogViewProps {
  readonly brandName: string;
  readonly tagline?: string | null;
  readonly state: CatalogDiscoveryState;
  readonly facets?: CatalogFacetModel;
  readonly products: readonly StorefrontProductCardModel[];
  readonly status: "OK" | "INVALID_QUERY" | "RATE_LIMITED";
  readonly errorReason?: "INVALID_CURSOR" | "INVALID_FILTERS";
  readonly errorMessage?: string;
  readonly retryAfterSeconds?: number;
  readonly invalidParams?: readonly CatalogInvalidParamNotice[];
  readonly hasMore?: boolean;
  readonly nextCursor?: string | null;
}

function hasActiveFacetFilters(state: CatalogDiscoveryState): boolean {
  return Boolean(
    state.category ||
    state.collection ||
    state.attrs.length > 0 ||
    state.minPricePaise !== null ||
    state.maxPricePaise !== null,
  );
}

export function ProductsCatalogView({
  brandName,
  tagline,
  state,
  facets = EMPTY_CATALOG_FACETS,
  products,
  status,
  errorReason,
  errorMessage,
  retryAfterSeconds,
  invalidParams = [],
  hasMore = false,
  nextCursor = null,
}: ProductsCatalogViewProps) {
  const firstPageHref = buildCatalogHref("/products", applyCatalogFilterPatch(state, {}));
  const clearedHref = buildCatalogHref("/products", clearAllCatalogFilters(state));
  const clearSearchHref = buildCatalogHref(
    "/products",
    applyCatalogFilterPatch(state, { q: null }),
  );
  const activeQuery = state.q;
  const hasActiveCursor = Boolean(state.cursor);
  const hasFacetFilters = hasActiveFacetFilters(state);

  return (
    <Section spacing="md" data-slot="products-catalog-view">
      <Container>
        <Stack gap="lg">
          <Breadcrumb
            items={
              activeQuery
                ? [
                    { label: "Home", href: "/" },
                    { label: "Products", href: "/products" },
                    { label: `Search: ${activeQuery}` },
                  ]
                : [{ label: "Home", href: "/" }, { label: "Products" }]
            }
          />

          <Stack gap="sm" className="max-w-2xl border-b border-border pb-6">
            <Text variant="caption" className="break-words text-accent-ink">
              {brandName}
            </Text>
            <Heading as="h1" variant="page" className="break-words">
              {activeQuery ? `Search results for “${activeQuery}”` : "Catalog"}
            </Heading>
            <div className="flex flex-wrap items-center gap-x-4 gap-y-2">
              <Text variant="muted" className="max-w-prose">
                {activeQuery
                  ? "Showing published products matching your search query across active filters."
                  : tagline || "Browse published products currently available from this merchant."}
              </Text>
              {activeQuery ? (
                <Link
                  href={clearSearchHref}
                  prefetch={false}
                  className="text-xs font-medium text-ink underline underline-offset-4 hover:text-accent-ink focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
                >
                  Clear search
                </Link>
              ) : null}
            </div>
          </Stack>

          {invalidParams.length > 0 ? (
            <Alert tone="warning" title="Some catalog URL parameters were adjusted">
              {invalidParams[0]?.message ??
                "Unsupported or invalid parameters were ignored to preserve safe catalog results."}
            </Alert>
          ) : null}

          {status === "RATE_LIMITED" ? (
            <ErrorState
              title="Too many catalog requests"
              description={
                retryAfterSeconds !== undefined
                  ? `Please wait about ${retryAfterSeconds} seconds before loading another catalog view.`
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
              basePath="/products"
              state={state}
              facets={facets}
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
                      ? "Catalog page link expired or invalid"
                      : "Invalid catalog filters"
                  }
                  description={
                    errorMessage ??
                    (errorReason === "INVALID_CURSOR"
                      ? "This pagination token no longer matches the current catalog criteria."
                      : "One or more filter criteria are not supported for this storefront.")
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
                activeQuery ? (
                  <EmptyState
                    title={`No matching products for “${activeQuery}”`}
                    description={
                      hasFacetFilters
                        ? "No published products matched both your search query and active filters. Clear filters or reset your search to continue browsing."
                        : "No published products matched your search terms. Try another query, return to the full catalog, or browse collections."
                    }
                    action={
                      <Inline gap="sm">
                        {hasFacetFilters ? (
                          <Button asChild variant="primary">
                            <Link href={clearedHref} prefetch={false}>
                              Clear all filters
                            </Link>
                          </Button>
                        ) : null}
                        <Button asChild variant={hasFacetFilters ? "outline" : "primary"}>
                          <Link href="/products" prefetch={false}>
                            View full catalog
                          </Link>
                        </Button>
                        <Button asChild variant="outline">
                          <Link href="/collections" prefetch={false}>
                            Browse collections
                          </Link>
                        </Button>
                      </Inline>
                    }
                  />
                ) : (
                  <ProductGrid
                    products={[]}
                    emptyTitle={
                      hasFacetFilters ? "No matching products" : "No published products yet"
                    }
                    emptyDescription={
                      hasFacetFilters
                        ? "No published products matched the active catalog filters. Remove one or clear filters to browse again."
                        : "Published products from this merchant will appear here once active."
                    }
                    emptyActionLabel={hasFacetFilters ? "Clear all filters" : "Browse collections"}
                    emptyActionHref={hasFacetFilters ? clearedHref : "/collections"}
                  />
                )
              ) : (
                <>
                  <ProductGrid
                    products={products}
                    prioritizeFirstRow
                    className="lg:grid-cols-3 xl:grid-cols-4"
                  />

                  {hasActiveCursor || (hasMore && nextCursor) ? (
                    <Inline
                      gap="sm"
                      justify="between"
                      align="center"
                      className="mt-6 border-t border-border pt-6"
                      data-slot="catalog-pagination"
                    >
                      <div>
                        {hasActiveCursor ? (
                          <Button asChild variant="outline">
                            <Link href={firstPageHref} prefetch={false}>
                              First page
                            </Link>
                          </Button>
                        ) : null}
                      </div>

                      <Text variant="subtle">
                        {hasMore
                          ? "More products available"
                          : hasActiveCursor
                            ? "End of catalog results"
                            : null}
                      </Text>

                      <div>
                        {hasMore && nextCursor ? (
                          <Button asChild variant="outline">
                            <Link
                              href={buildCatalogHref(
                                "/products",
                                withCatalogCursor(state, nextCursor),
                              )}
                              prefetch={false}
                            >
                              Load more products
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
