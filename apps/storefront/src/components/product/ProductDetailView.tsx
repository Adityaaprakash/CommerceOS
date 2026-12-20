import Link from "next/link";
import {
  AvailabilityBadge,
  Badge,
  Breadcrumb,
  Container,
  Divider,
  Heading,
  PriceDisplay,
  Section,
  Stack,
  Text,
} from "@commerceos/ui";
import type { ProductDetailModel } from "../../lib/storefront/product-detail-types";
import { RichTextRenderer } from "../content/RichTextRenderer";
import { ProductGallery } from "./ProductGallery";
import { ProductInformationSection } from "./ProductInformationSection";

export interface ProductDetailViewProps {
  readonly product: ProductDetailModel;
  readonly brandName: string;
  readonly publishedPageSlugs?: readonly string[];
}

export function ProductDetailView({
  product,
  brandName,
  publishedPageSlugs = [],
}: ProductDetailViewProps) {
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

            <div className="grid grid-cols-1 items-start gap-8 lg:grid-cols-12 lg:gap-12">
              <div className="min-w-0 lg:sticky lg:top-20 lg:col-span-5">
                <ProductGallery productTitle={product.title} images={product.images} />
              </div>

              <div className="min-w-0 lg:col-span-7">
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
                      <Badge tone="neutral">Cash on delivery eligible</Badge>
                    ) : null}
                  </div>

                  {singleVariant ? (
                    <Text variant="subtle" className="text-xs">
                      SKU: {singleVariant.sku}
                    </Text>
                  ) : null}

                  {product.descriptionDocument.blocks.length > 0 ? (
                    <div data-slot="product-description" className="pt-1">
                      <RichTextRenderer document={product.descriptionDocument} />
                    </div>
                  ) : null}

                  <Divider />

                  <div className="space-y-2.5" data-slot="pdp-variant-summary">
                    <Heading as="h2" variant="card">
                      Available configurations
                    </Heading>
                    <ul className="space-y-2" aria-label="Product configurations">
                      {product.variants.map((variant) => (
                        <li
                          key={variant.id}
                          className="flex flex-wrap items-center justify-between gap-2 rounded-[6px] border border-border bg-surface px-3 py-2.5 text-sm"
                        >
                          <div className="min-w-0">
                            <span className="break-words font-medium text-ink">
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

                  <ProductInformationSection
                    product={product}
                    publishedPageSlugs={publishedPageSlugs}
                  />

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
