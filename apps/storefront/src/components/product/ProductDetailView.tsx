import Link from "next/link";
import {
  AvailabilityBadge,
  Badge,
  Breadcrumb,
  Container,
  Divider,
  Heading,
  MediaFrame,
  PriceDisplay,
  Section,
  Stack,
  Text,
} from "@commerceos/ui";
import type { ProductDetailModel } from "../../lib/storefront/product-detail-types";

export interface ProductDetailViewProps {
  readonly product: ProductDetailModel;
  readonly brandName: string;
}

export function ProductDetailView({ product, brandName }: ProductDetailViewProps) {
  const primaryImage = product.images[0] ?? null;
  const primaryCategory = product.categories[0] ?? null;
  const isSingleVariant = product.variants.length === 1;
  const singleVariant = isSingleVariant ? product.variants[0]! : null;

  return (
    <div data-slot="product-detail-page">
      <Section spacing="md">
        <Container>
          <Stack gap="lg">
            <Breadcrumb
              items={[
                { label: "Home", href: "/" },
                { label: "Shop", href: "/products" },
                ...(primaryCategory
                  ? [
                      {
                        label: primaryCategory.title,
                        href: `/products?category=${encodeURIComponent(primaryCategory.slug)}`,
                      },
                    ]
                  : []),
                { label: product.title },
              ]}
            />

            <div className="grid grid-cols-1 gap-8 lg:grid-cols-12 lg:gap-12">
              <div className="lg:col-span-6">
                <MediaFrame
                  src={primaryImage?.src ?? null}
                  alt={primaryImage?.alt ?? product.title}
                  ratio="4/5"
                  loading="eager"
                />
              </div>

              <div className="lg:col-span-6">
                <Stack gap="md">
                  <div className="space-y-2">
                    <Text variant="caption" className="break-words text-accent-ink">
                      {brandName}
                    </Text>
                    <Heading as="h1" variant="page" className="break-words">
                      {product.title}
                    </Heading>
                  </div>

                  <div className="flex flex-wrap items-center gap-3">
                    {product.priceSummary.isRange ? (
                      <div
                        data-slot="price-display"
                        className="inline-flex flex-wrap items-baseline gap-2"
                      >
                        <span className="cos-tabular text-xl font-semibold text-ink">
                          {product.priceSummary.formattedPrice}
                        </span>
                      </div>
                    ) : (
                      <PriceDisplay
                        amountMinor={product.priceSummary.minAmountMinor}
                        compareAtMinor={product.priceSummary.compareAtMinor}
                        currency={product.priceSummary.currency}
                        className="text-xl"
                      />
                    )}
                    <AvailabilityBadge
                      state={product.anyVariantInStock ? "IN_STOCK" : "OUT_OF_STOCK"}
                    />
                    {product.codAllowed ? (
                      <Badge tone="neutral">Cash on delivery available</Badge>
                    ) : null}
                  </div>

                  {singleVariant ? (
                    <Text variant="subtle" className="text-xs">
                      SKU: {singleVariant.sku}
                    </Text>
                  ) : null}

                  {product.description ? (
                    <Text variant="body" className="whitespace-pre-line break-words text-ink-muted">
                      {product.description}
                    </Text>
                  ) : null}

                  <Divider />

                  <div className="space-y-2" data-slot="pdp-variant-summary">
                    <Heading as="h2" variant="card">
                      Available configurations
                    </Heading>
                    <ul className="space-y-2" aria-label="Product configurations">
                      {product.variants.map((variant) => (
                        <li
                          key={variant.id}
                          className="flex flex-wrap items-center justify-between gap-2 rounded-[6px] border border-border bg-surface px-3 py-2 text-sm"
                        >
                          <div className="min-w-0">
                            <span className="font-medium text-ink">
                              {variant.options.length > 0
                                ? variant.options.map((opt) => opt.valueLabel).join(" / ")
                                : variant.optionSignature}
                            </span>
                            <span className="ml-2 text-xs text-ink-subtle">SKU {variant.sku}</span>
                          </div>
                          <div className="flex items-center gap-3">
                            <span className="cos-tabular font-medium text-ink">
                              {variant.price.formattedPrice}
                            </span>
                            <AvailabilityBadge
                              state={variant.inStock ? "IN_STOCK" : "OUT_OF_STOCK"}
                            />
                          </div>
                        </li>
                      ))}
                    </ul>
                  </div>

                  {product.attributes.length > 0 || product.countryOfOriginLabel ? (
                    <dl className="grid grid-cols-1 gap-x-6 gap-y-2 border-t border-border pt-4 text-sm sm:grid-cols-2">
                      {product.attributes.map((attr) => (
                        <div key={attr.code} className="min-w-0">
                          <dt className="text-xs font-medium uppercase tracking-[0.06em] text-ink-subtle">
                            {attr.label}
                          </dt>
                          <dd className="break-words text-ink">{attr.values.join(", ")}</dd>
                        </div>
                      ))}
                      {product.countryOfOriginLabel ? (
                        <div className="min-w-0">
                          <dt className="text-xs font-medium uppercase tracking-[0.06em] text-ink-subtle">
                            Country of origin
                          </dt>
                          <dd className="break-words text-ink">{product.countryOfOriginLabel}</dd>
                        </div>
                      ) : null}
                    </dl>
                  ) : null}

                  <div className="pt-2 text-xs text-ink-muted">
                    <Link
                      href="/products"
                      prefetch={false}
                      className="underline underline-offset-4 hover:text-ink"
                    >
                      Continue browsing catalog
                    </Link>
                  </div>
                </Stack>
              </div>
            </div>
          </Stack>
        </Container>
      </Section>
    </div>
  );
}
