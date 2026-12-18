import Link from "next/link";
import { Container, Heading, Section, Stack, TextLink } from "@commerceos/ui";
import type {
  FeaturedCollectionsSectionModel,
  StorefrontCollectionCardModel,
} from "../../lib/storefront/content-types";
import { CollectionGrid } from "../catalog/CollectionGrid";

export interface FeaturedCollectionsSectionProps {
  readonly section: FeaturedCollectionsSectionModel;
  readonly collections: readonly StorefrontCollectionCardModel[];
}

export function FeaturedCollectionsSection({
  section,
  collections,
}: FeaturedCollectionsSectionProps) {
  const visibleCollections = collections.slice(0, section.maxItems);

  return (
    <Section spacing="md" data-slot="featured-collections-section">
      <Container>
        <Stack gap="lg">
          <div className="flex flex-wrap items-baseline justify-between gap-4 border-b border-border pb-4">
            <Heading as="h2" variant="section" className="break-words">
              {section.heading}
            </Heading>
            <TextLink asChild variant="subtle" className="text-sm font-medium">
              <Link href="/collections" prefetch={false}>
                View all collections
              </Link>
            </TextLink>
          </div>

          <CollectionGrid
            collections={visibleCollections}
            emptyTitle="No collections published yet"
            emptyDescription="Published collections will appear here once added by the merchant."
          />
        </Stack>
      </Container>
    </Section>
  );
}
