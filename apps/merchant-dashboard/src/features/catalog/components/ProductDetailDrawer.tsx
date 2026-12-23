import { useQuery } from "@tanstack/react-query";
import { Alert, Badge, Button, Drawer, ErrorState, Skeleton } from "@commerceos/ui";
import type { ProductSummaryResponse } from "@commerceos/api-client";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { getMerchantErrorMessage } from "../../../lib/api/errors";
import { merchantQueryKeys } from "../../../lib/query/query-keys";
import { PermissionGate } from "../../permissions/PermissionGuards";
import { getCatalogProduct } from "../api/catalog-api";
import { formatCatalogTimestamp, formatTaxClassLabel } from "../catalog-format";
import { ProductStatusBadge } from "./ProductStatusBadge";

export interface ProductDetailDrawerProps {
  readonly tenantId: string;
  readonly productSummary: ProductSummaryResponse | null;
  readonly onClose: () => void;
  readonly onRequestArchive: (product: ProductSummaryResponse) => void;
}

export function ProductDetailDrawer({
  tenantId,
  productSummary,
  onClose,
  onRequestArchive,
}: ProductDetailDrawerProps) {
  const { apiClient } = useMerchantRuntime();
  const productId = productSummary?.id ?? "";

  const detailQuery = useQuery({
    queryKey: merchantQueryKeys.tenant(tenantId).productDetail(productId),
    queryFn: ({ signal }) => getCatalogProduct(apiClient, productId, signal),
    enabled: Boolean(productSummary && productId && tenantId),
  });

  const product = detailQuery.data;

  return (
    <Drawer
      open={Boolean(productSummary)}
      onClose={onClose}
      title={product?.title ?? productSummary?.title ?? "Product details"}
      description={product?.slug ?? productSummary?.slug}
      closeLabel="Close product details"
      footer={
        <div className="flex w-full flex-wrap items-center justify-between gap-2">
          <PermissionGate anyOf={["CATALOG_WRITE"]} mode="hide">
            {productSummary && (product?.status ?? productSummary.status) !== "ARCHIVED" ? (
              <Button
                variant="outline"
                size="md"
                onClick={() =>
                  onRequestArchive(
                    product
                      ? {
                          ...productSummary,
                          title: product.title,
                          slug: product.slug,
                          status: product.status,
                          version: product.version,
                          updatedAt: product.updatedAt,
                        }
                      : productSummary,
                  )
                }
              >
                Archive product
              </Button>
            ) : (
              <span />
            )}
          </PermissionGate>
          <Button variant="primary" size="md" onClick={onClose}>
            Done
          </Button>
        </div>
      }
    >
      {detailQuery.isLoading ? (
        <div className="space-y-4" aria-busy="true" aria-label="Loading product details">
          <Skeleton className="h-5 w-32" />
          <Skeleton className="h-16 w-full" />
          <Skeleton className="h-24 w-full" />
        </div>
      ) : detailQuery.isError ? (
        <ErrorState
          title="Unable to load product details"
          description={getMerchantErrorMessage(detailQuery.error)}
          action={
            <Button
              variant="outline"
              size="md"
              onClick={() => {
                void detailQuery.refetch();
              }}
            >
              Retry
            </Button>
          }
        />
      ) : product ? (
        <div className="space-y-5">
          <div className="flex flex-wrap items-center gap-2">
            <ProductStatusBadge status={product.status} />
            <Badge tone="neutral">Version {product.version}</Badge>
          </div>

          <dl className="grid grid-cols-1 gap-4 text-sm sm:grid-cols-2">
            <div className="min-w-0">
              <dt className="text-xs font-medium uppercase tracking-[0.04em] text-ink-muted">
                Slug
              </dt>
              <dd className="mt-1 break-all font-mono text-xs text-ink">{product.slug}</dd>
            </div>
            <div>
              <dt className="text-xs font-medium uppercase tracking-[0.04em] text-ink-muted">
                Tax class
              </dt>
              <dd className="mt-1 text-ink">{formatTaxClassLabel(product.taxClass)}</dd>
            </div>
            <div>
              <dt className="text-xs font-medium uppercase tracking-[0.04em] text-ink-muted">
                HSN code
              </dt>
              <dd className="mt-1 font-mono text-xs text-ink">{product.hsnCode || "—"}</dd>
            </div>
            <div>
              <dt className="text-xs font-medium uppercase tracking-[0.04em] text-ink-muted">
                Country of origin
              </dt>
              <dd className="mt-1 text-ink">{product.countryOfOrigin || "—"}</dd>
            </div>
            <div>
              <dt className="text-xs font-medium uppercase tracking-[0.04em] text-ink-muted">
                Cash on delivery
              </dt>
              <dd className="mt-1 text-ink">{product.codAllowed ? "Allowed" : "Not allowed"}</dd>
            </div>
            <div>
              <dt className="text-xs font-medium uppercase tracking-[0.04em] text-ink-muted">
                Size guide
              </dt>
              <dd className="mt-1 text-ink">
                {product.sizeGuideId
                  ? product.sizeGuideOverride
                    ? "Template + override"
                    : "Template linked"
                  : product.sizeGuideOverride
                    ? "Product override"
                    : "None"}
              </dd>
            </div>
            <div>
              <dt className="text-xs font-medium uppercase tracking-[0.04em] text-ink-muted">
                Published
              </dt>
              <dd className="mt-1 text-ink">{formatCatalogTimestamp(product.publishedAt)}</dd>
            </div>
            <div>
              <dt className="text-xs font-medium uppercase tracking-[0.04em] text-ink-muted">
                Last updated
              </dt>
              <dd className="mt-1 text-ink">{formatCatalogTimestamp(product.updatedAt)}</dd>
            </div>
          </dl>

          <div className="space-y-1.5 border-t border-border pt-4">
            <h3 className="text-xs font-semibold uppercase tracking-[0.04em] text-ink-muted">
              Description
            </h3>
            <p className="whitespace-pre-line break-words text-sm leading-relaxed text-ink">
              {product.description || "No description provided yet."}
            </p>
          </div>

          <Alert tone="info" title="Editor & publication workflow">
            Metadata editing, categories, attributes, and SKU variants arrive in Phase 9B.2.
            Customization add-ons arrive in 9B.3, media uploads in 9B.4, and full publication
            readiness controls in 9B.5.
          </Alert>
        </div>
      ) : null}
    </Drawer>
  );
}
