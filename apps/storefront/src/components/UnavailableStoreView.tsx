import Link from "next/link";
import { Button, Container, Heading, Section, Stack, Text } from "@commerceos/ui";

export interface UnavailableStoreViewProps {
  readonly showHomeLink?: boolean;
}

export function UnavailableStoreView({ showHomeLink = false }: UnavailableStoreViewProps) {
  return (
    <main className="min-h-screen bg-canvas text-ink">
      <Section spacing="lg">
        <Container narrow>
          <Stack
            gap="md"
            className="mx-auto max-w-xl rounded-[8px] border border-border bg-surface p-6 md:p-8"
          >
            <Text variant="caption">Storefront Unavailable</Text>
            <Heading as="h1" variant="page">
              This storefront is currently unavailable
            </Heading>
            <Text variant="muted">
              The store or page you requested could not be found or is not currently published for
              public browsing.
            </Text>
            {showHomeLink ? (
              <div>
                <Button asChild variant="outline">
                  <Link href="/">Return to storefront</Link>
                </Button>
              </div>
            ) : null}
          </Stack>
        </Container>
      </Section>
    </main>
  );
}
