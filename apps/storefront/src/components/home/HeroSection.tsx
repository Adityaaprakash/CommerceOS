import Link from "next/link";
import { Button, Container, Heading, Inline, Section, Stack, Text } from "@commerceos/ui";
import type { HeroSectionModel } from "../../lib/storefront/content-types";

export interface HeroSectionProps {
  readonly section: HeroSectionModel;
  readonly merchantName: string;
  readonly hasCollectionsLink?: boolean;
}

export function HeroSection({
  section,
  merchantName,
  hasCollectionsLink = true,
}: HeroSectionProps) {
  const showSecondaryCollections = hasCollectionsLink && section.ctaHref !== "/collections";
  const showMerchantKicker =
    merchantName.trim().length > 0 &&
    merchantName.trim().toLowerCase() !== section.heading.trim().toLowerCase();

  return (
    <Section spacing="lg" data-slot="hero-section" className="border-b border-border bg-surface">
      <Container>
        <div className="py-4 md:py-10">
          <Stack gap="lg" className="max-w-3xl">
            <Stack gap="sm">
              {showMerchantKicker ? (
                <Text variant="caption" className="break-words text-accent-ink">
                  {merchantName}
                </Text>
              ) : null}
              <Heading as="h1" variant="display" className="break-words">
                {section.heading}
              </Heading>
              {section.subheading ? (
                <Text variant="muted" className="max-w-2xl text-base md:text-lg">
                  {section.subheading}
                </Text>
              ) : null}
            </Stack>

            {section.ctaLabel && section.ctaHref ? (
              <Inline gap="sm">
                <Button asChild variant="primary" size="lg">
                  <Link href={section.ctaHref} prefetch={false}>
                    {section.ctaLabel}
                  </Link>
                </Button>
                {showSecondaryCollections ? (
                  <Button asChild variant="outline" size="lg">
                    <Link href="/collections" prefetch={false}>
                      Collections
                    </Link>
                  </Button>
                ) : null}
              </Inline>
            ) : null}
          </Stack>
        </div>
      </Container>
    </Section>
  );
}
