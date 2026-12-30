import { Alert, Container, Heading, Section, Stack, Text } from "@commerceos/ui";

export function PreviewErrorView({
  title,
  message,
}: {
  readonly title: string;
  readonly message: string;
}) {
  return (
    <main id="main-content" className="min-h-screen bg-canvas text-ink">
      <Section spacing="lg">
        <Container>
          <Stack
            gap="lg"
            className="mx-auto max-w-xl rounded-[8px] border border-border bg-surface p-6 md:p-8"
          >
            <Heading as="h1" variant="page">
              {title}
            </Heading>
            <Alert tone="warning" title="Preview unavailable">
              <Text variant="muted">{message}</Text>
            </Alert>
            <Text variant="caption" className="text-ink-muted">
              Return to the CommerceOS merchant dashboard under Theme or Pages to issue a fresh
              signed preview link.
            </Text>
          </Stack>
        </Container>
      </Section>
    </main>
  );
}
