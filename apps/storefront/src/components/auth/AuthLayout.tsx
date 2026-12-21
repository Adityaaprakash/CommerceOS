import * as React from "react";
import { Container, Heading, Section, Stack, Text } from "@commerceos/ui";

export interface AuthLayoutProps {
  readonly brandName: string;
  readonly title: string;
  readonly description: string;
  readonly footer?: React.ReactNode;
  readonly children: React.ReactNode;
}

export function AuthLayout({
  brandName,
  title,
  description,
  footer,
  children,
}: AuthLayoutProps): React.JSX.Element {
  return (
    <Section spacing="lg" data-slot="auth-page">
      <Container>
        <div className="mx-auto w-full max-w-md">
          <Stack gap="lg" className="rounded-[8px] border border-border bg-surface p-5 sm:p-8">
            <div className="space-y-1.5 border-b border-border pb-4">
              <Text variant="caption" className="text-accent-ink">
                {brandName}
              </Text>
              <Heading as="h1" variant="page" className="break-words">
                {title}
              </Heading>
              <Text variant="muted" className="text-sm">
                {description}
              </Text>
            </div>

            {children}

            {footer ? <div className="border-t border-border pt-4 text-sm">{footer}</div> : null}
          </Stack>
        </div>
      </Container>
    </Section>
  );
}
