import Link from "next/link";
import { Breadcrumb, Container, Section, Stack } from "@commerceos/ui";
import type { ProductDetailModel } from "../../lib/storefront/product-detail-types";
import { RichTextRenderer } from "../content/RichTextRenderer";
import { ProductConfigurationShell } from "./ProductConfigurationShell";
import { ProductInformationSection } from "./ProductInformationSection";

export interface ProductDetailViewProps {
  readonly product: ProductDetailModel;
  readonly brandName: string;
  readonly publishedPageSlugs?: readonly string[];
  readonly initialSkuParam?: string | null;
  readonly initialVariantIdParam?: string | null;
}

export function ProductDetailView({
  product,
  brandName,
  publishedPageSlugs = [],
  initialSkuParam = null,
  initialVariantIdParam = null,
}: ProductDetailViewProps) {
  const primaryCategory = product.categories[0] ?? null;

  return (
    <div data-slot="product-detail-page" className="pb-24 md:pb-0">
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

            <ProductConfigurationShell
              product={product}
              brandName={brandName}
              initialSkuParam={initialSkuParam}
              initialVariantIdParam={initialVariantIdParam}
              descriptionSlot={
                product.descriptionDocument.blocks.length > 0 ? (
                  <div data-slot="product-description" className="pt-1">
                    <RichTextRenderer document={product.descriptionDocument} />
                  </div>
                ) : null
              }
              informationSlot={
                <ProductInformationSection
                  product={product}
                  publishedPageSlugs={publishedPageSlugs}
                />
              }
              footerLinkSlot={
                <div className="pt-2 text-xs text-ink-muted">
                  <Link
                    href="/products"
                    prefetch={false}
                    className="underline underline-offset-4 hover:text-ink"
                  >
                    Continue browsing catalog
                  </Link>
                </div>
              }
            />
          </Stack>
        </Container>
      </Section>
    </div>
  );
}
