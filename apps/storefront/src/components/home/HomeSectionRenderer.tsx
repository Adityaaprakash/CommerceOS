import { Container, Heading, Section, Stack } from "@commerceos/ui";
import type {
  StorefrontCollectionCardModel,
  StorefrontHomeSectionModel,
  StorefrontProductCardModel,
} from "../../lib/storefront/content-types";
import { AnnouncementStrip } from "./AnnouncementStrip";
import { EditorialSection } from "./EditorialSection";
import { FeaturedCollectionsSection } from "./FeaturedCollectionsSection";
import { FeaturedProductsSection } from "./FeaturedProductsSection";
import { HeroSection } from "./HeroSection";

export interface HomeSectionRendererProps {
  readonly merchantName: string;
  readonly sections: readonly StorefrontHomeSectionModel[];
  readonly collections: readonly StorefrontCollectionCardModel[];
  readonly products: readonly StorefrontProductCardModel[];
}

export function HomeSectionRenderer({
  merchantName,
  sections,
  collections,
  products,
}: HomeSectionRendererProps) {
  const hasHero = sections.some((section) => section.type === "HERO");

  return (
    <>
      {!hasHero ? (
        <Section spacing="md" className="border-b border-border bg-surface">
          <Container>
            <Stack gap="sm">
              <Heading as="h1" variant="display" className="break-words">
                {merchantName}
              </Heading>
            </Stack>
          </Container>
        </Section>
      ) : null}

      {sections.map((section) => {
        switch (section.type) {
          case "ANNOUNCEMENT":
            return <AnnouncementStrip key={section.id} section={section} />;
          case "HERO":
            return (
              <HeroSection
                key={section.id}
                section={section}
                merchantName={merchantName}
                hasCollectionsLink
              />
            );
          case "FEATURED_COLLECTIONS":
            return (
              <FeaturedCollectionsSection
                key={section.id}
                section={section}
                collections={collections}
              />
            );
          case "NEW_ARRIVALS":
            return (
              <FeaturedProductsSection key={section.id} section={section} products={products} />
            );
          case "TRUST_POLICY_STRIP":
            return <EditorialSection key={section.id} section={section} />;
          case "FOOTER":
            // StorefrontFooter renders authoritative footer metadata once in StorefrontLayout.
            return null;
        }
      })}
    </>
  );
}
