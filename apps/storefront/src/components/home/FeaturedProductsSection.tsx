import Link from "next/link";
import { Container, Heading, Section, Stack, TextLink } from "@commerceos/ui";
import type {
  NewArrivalsSectionModel,
  StorefrontProductCardModel,
} from "../../lib/storefront/content-types";
import { ProductGrid } from "../catalog/ProductGrid";

export interface FeaturedProductsSectionProps {
  readonly section: NewArrivalsSectionModel;
  readonly products: readonly StorefrontProductCardModel[];
  readonly prioritizeFirstRow?: boolean;
}

export function FeaturedProductsSection({
  section,
  products,
  prioritizeFirstRow = true,
}: FeaturedProductsSectionProps) {
  const visibleProducts = products.slice(0, section.maxItems);

  return (
    <Section spacing="md" data-slot="featured-products-section">
      <Container>
        <Stack gap="lg">
          <div className="flex flex-wrap items-baseline justify-between gap-4 border-b border-border pb-4">
            <Heading as="h2" variant="section" className="break-words">
              {section.heading}
            </Heading>
            <TextLink asChild variant="subtle" className="text-sm font-medium">
              <Link href="/products" prefetch={false}>
                Browse catalog
              </Link>
            </TextLink>
          </div>

          <ProductGrid
            products={visibleProducts}
            emptyTitle="No published products yet"
            emptyDescription="Published catalog items will appear here once active."
            emptyActionLabel="Explore collections"
            emptyActionHref="/collections"
            prioritizeFirstRow={prioritizeFirstRow}
          />
        </Stack>
      </Container>
    </Section>
  );
}
