import Link from "next/link";
import type { StorefrontConfigResponse } from "@commerceos/api-client";
import { Button, Container, Heading, Inline, Section, Stack, Text } from "@commerceos/ui";
import type { SsrShopperSession } from "../lib/auth/session-types";
import type { CartBootstrapState } from "../lib/cart/cart-contract";
import {
  buildStorefrontNavigation,
  resolveStorefrontBrandName,
} from "../lib/navigation/storefront-navigation";
import { StorefrontLayout } from "./layout/StorefrontLayout";

export interface PublishedStorefrontShellProps {
  readonly config: StorefrontConfigResponse;
  readonly resolvedHost: string;
  readonly session?: SsrShopperSession;
  readonly initialCart?: CartBootstrapState;
  readonly cspNonce?: string;
  readonly themeStylesheetHref?: string;
  readonly children?: React.ReactNode;
}

export function PublishedStorefrontShell({
  config,
  resolvedHost,
  session = { status: "ANONYMOUS" },
  initialCart,
  cspNonce,
  themeStylesheetHref,
  children,
}: PublishedStorefrontShellProps) {
  const brandName = resolveStorefrontBrandName(config);
  const tagline =
    config.theme?.settings?.footer?.tagline?.trim() ||
    "Curated products and collections from this merchant.";
  const navItems = buildStorefrontNavigation(config);
  const primaryLink = navItems[0];

  return (
    <StorefrontLayout
      config={config}
      session={session}
      initialCart={initialCart}
      cspNonce={cspNonce}
      themeStylesheetHref={themeStylesheetHref}
    >
      {children ?? (
        <Section spacing="lg">
          <Container>
            <Stack
              gap="lg"
              className="max-w-2xl rounded-[8px] border border-border bg-surface p-6 md:p-10"
            >
              <Stack gap="sm">
                <Text variant="caption" className="break-words">
                  {resolvedHost}
                </Text>
                <Heading as="h1" variant="display" className="break-words">
                  {brandName}
                </Heading>
                <Text variant="muted" className="max-w-prose">
                  {tagline}
                </Text>
              </Stack>

              {primaryLink ? (
                <Inline gap="sm">
                  <Button asChild variant="primary">
                    <Link href={primaryLink.href} prefetch={false}>
                      {primaryLink.label}
                    </Link>
                  </Button>
                  {navItems[1] ? (
                    <Button asChild variant="outline">
                      <Link href={navItems[1].href} prefetch={false}>
                        {navItems[1].label}
                      </Link>
                    </Button>
                  ) : null}
                </Inline>
              ) : null}
            </Stack>
          </Container>
        </Section>
      )}
    </StorefrontLayout>
  );
}
