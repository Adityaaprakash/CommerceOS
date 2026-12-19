import Link from "next/link";
import {
  Breadcrumb,
  Button,
  Container,
  Divider,
  EmptyState,
  Heading,
  Inline,
  Section,
  Stack,
  Text,
  TextLink,
} from "@commerceos/ui";
import type { StorefrontNavLink } from "../../lib/navigation/storefront-navigation";
import type { StorefrontContentPageModel } from "../../lib/storefront/page-presentation";
import { EditorialSection } from "../home/EditorialSection";
import { GrievanceInformation } from "./GrievanceInformation";
import { RichTextRenderer } from "./RichTextRenderer";
import { SellerDisclosure } from "./SellerDisclosure";

export interface PolicyPageViewProps {
  readonly page: StorefrontContentPageModel;
  readonly publishedPages?: readonly StorefrontNavLink[];
}

function formatPublishedDate(rawIso: string | null): string | null {
  if (!rawIso) {
    return null;
  }
  const parsed = new Date(rawIso);
  if (Number.isNaN(parsed.getTime())) {
    return null;
  }
  return new Intl.DateTimeFormat("en-IN", {
    day: "numeric",
    month: "short",
    year: "numeric",
    timeZone: "UTC",
  }).format(parsed);
}

export function PolicyPageView({ page, publishedPages = [] }: PolicyPageViewProps) {
  const formattedDate = formatPublishedDate(page.publishedAt);
  const heroSubheading =
    page.heroSection?.subheading &&
    page.heroSection.subheading.trim().toLowerCase() !== page.seoDescription?.trim().toLowerCase()
      ? page.heroSection.subheading
      : null;

  // Defer Phase 8C /products CTA links until the catalog route exists.
  const safeHeroCta =
    page.heroSection?.ctaLabel &&
    page.heroSection?.ctaHref &&
    page.heroSection.ctaHref !== "/products"
      ? { label: page.heroSection.ctaLabel, href: page.heroSection.ctaHref }
      : null;

  const hasBodyContent = page.richText.blocks.length > 0;
  const siblingPages = publishedPages.filter((item) => item.href !== `/pages/${page.slug}`);

  return (
    <div data-slot="policy-page">
      <Section spacing="md">
        <Container>
          <Stack gap="lg" className="mx-auto max-w-3xl">
            <Breadcrumb items={[{ label: "Home", href: "/" }, { label: page.title }]} />

            <header className="space-y-3 border-b border-border pb-6">
              <Text variant="caption" className="break-words text-accent-ink">
                {page.brandName}
              </Text>
              <Heading as="h1" variant="page" className="break-words">
                {page.title}
              </Heading>
              {heroSubheading || page.seoDescription ? (
                <Text variant="muted" className="max-w-prose text-base">
                  {page.seoDescription ?? heroSubheading}
                </Text>
              ) : null}
              {formattedDate ? (
                <Text variant="subtle" className="text-xs">
                  Published {formattedDate}
                </Text>
              ) : null}
              {safeHeroCta ? (
                <div className="pt-2">
                  <Button asChild variant="outline" size="sm">
                    <Link href={safeHeroCta.href} prefetch={false}>
                      {safeHeroCta.label}
                    </Link>
                  </Button>
                </div>
              ) : null}
            </header>

            {hasBodyContent ? (
              <RichTextRenderer document={page.richText} />
            ) : (
              <EmptyState
                title="Page copy not yet published"
                description="The merchant has published this page entry, though detailed policy copy has not been added yet."
                action={
                  <Button asChild variant="outline">
                    <Link href="/collections" prefetch={false}>
                      Browse collections
                    </Link>
                  </Button>
                }
              />
            )}

            {page.trustItems.length > 0 ? (
              <EditorialSection
                section={{
                  id: `${page.id}-trust`,
                  position: 0,
                  schemaVersion: 1,
                  type: "TRUST_POLICY_STRIP",
                  items: page.trustItems,
                }}
              />
            ) : null}

            {page.showDisclosureSummary ? (
              <Stack gap="md" className="pt-2">
                <Divider />
                <SellerDisclosure disclosures={page.disclosures} />
                <GrievanceInformation disclosures={page.disclosures} />
              </Stack>
            ) : null}

            {siblingPages.length > 0 ? (
              <nav
                aria-label="Published storefront information pages"
                className="border-t border-border pt-6"
              >
                <Stack gap="sm">
                  <Text variant="caption">More Storefront Information</Text>
                  <Inline gap="md" className="flex-wrap">
                    {siblingPages.map((item) => (
                      <TextLink key={item.href} asChild variant="subtle" className="text-sm">
                        <Link href={item.href} prefetch={false}>
                          {item.label}
                        </Link>
                      </TextLink>
                    ))}
                  </Inline>
                </Stack>
              </nav>
            ) : null}
          </Stack>
        </Container>
      </Section>
    </div>
  );
}
