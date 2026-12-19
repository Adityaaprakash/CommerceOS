import Link from "next/link";
import {
  Breadcrumb,
  Button,
  Container,
  Heading,
  Inline,
  Section,
  Stack,
  Text,
  TextLink,
} from "@commerceos/ui";
import type { StorefrontCollectionCardModel } from "../../lib/storefront/content-types";
import { CollectionGrid } from "./CollectionGrid";

export interface CollectionsIndexViewProps {
  readonly brandName: string;
  readonly tagline?: string | null;
  readonly collections: readonly StorefrontCollectionCardModel[];
  readonly hasActiveCursor?: boolean;
  readonly nextCursor?: string | null;
  readonly hasMore?: boolean;
}

export function CollectionsIndexView({
  brandName,
  tagline,
  collections,
  hasActiveCursor = false,
  nextCursor = null,
  hasMore = false,
}: CollectionsIndexViewProps) {
  return (
    <Section spacing="md" data-slot="collections-index-view">
      <Container>
        <Stack gap="lg">
          <Breadcrumb items={[{ label: "Home", href: "/" }, { label: "Collections" }]} />

          <div className="flex flex-wrap items-end justify-between gap-4 border-b border-border pb-6">
            <Stack gap="sm" className="max-w-2xl">
              <Text variant="caption" className="break-words text-accent-ink">
                {brandName}
              </Text>
              <Heading as="h1" variant="page" className="break-words">
                Collections
              </Heading>
              {tagline ? (
                <Text variant="muted" className="max-w-prose">
                  {tagline}
                </Text>
              ) : (
                <Text variant="muted" className="max-w-prose">
                  Browse curated collections currently published by this merchant.
                </Text>
              )}
            </Stack>
            <TextLink asChild variant="subtle" className="text-sm font-medium">
              <Link href="/products" prefetch={false}>
                Browse all products
              </Link>
            </TextLink>
          </div>

          <CollectionGrid
            collections={collections}
            emptyTitle="No collections published yet"
            emptyDescription="Published collections from this merchant will appear here once active."
            emptyActionLabel="Return to home"
            emptyActionHref="/"
          />

          {hasActiveCursor || (hasMore && nextCursor) ? (
            <Inline gap="sm" justify="between" className="border-t border-border pt-6">
              <div>
                {hasActiveCursor ? (
                  <Button asChild variant="outline">
                    <Link href="/collections" prefetch={false}>
                      First page
                    </Link>
                  </Button>
                ) : null}
              </div>
              <div>
                {hasMore && nextCursor ? (
                  <Button asChild variant="outline">
                    <Link
                      href={`/collections?cursor=${encodeURIComponent(nextCursor)}`}
                      prefetch={false}
                    >
                      More collections
                    </Link>
                  </Button>
                ) : null}
              </div>
            </Inline>
          ) : null}
        </Stack>
      </Container>
    </Section>
  );
}
