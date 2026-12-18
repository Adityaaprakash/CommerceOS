import { Alert, Container, Heading, Section, Stack, Text } from "@commerceos/ui";

export function StorefrontServiceErrorView() {
  return (
    <main className="min-h-screen bg-canvas text-ink">
      <Section spacing="lg">
        <Container narrow>
          <Stack
            gap="md"
            className="mx-auto max-w-xl rounded-[8px] border border-border bg-surface p-6 md:p-8"
          >
            <Text variant="caption">Temporary Service Notice</Text>
            <Heading as="h1" variant="page">
              Storefront temporarily unavailable
            </Heading>
            <Alert tone="warning" title="Connection interrupted">
              We are unable to load storefront configuration right now. Please refresh in a moment.
            </Alert>
          </Stack>
        </Container>
      </Section>
    </main>
  );
}
