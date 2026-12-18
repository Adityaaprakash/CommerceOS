import { ShieldCheck } from "lucide-react";
import type { StorefrontConfigResponse } from "@commerceos/api-client";
import {
  AppShell,
  Badge,
  Button,
  Heading,
  Inline,
  resolveSafeStorefrontTheme,
  Stack,
  Text,
} from "@commerceos/ui";
import { formatInrFromMinor } from "@commerceos/validation";
import type { SsrShopperSession } from "../lib/auth/session-types";
import { ShopperSessionProvider } from "./auth/ShopperSessionProvider";
import { ShopperSessionStatus } from "./auth/ShopperSessionStatus";

export interface PublishedStorefrontShellProps {
  readonly config: StorefrontConfigResponse;
  readonly resolvedHost: string;
  readonly session?: SsrShopperSession;
}

export function PublishedStorefrontShell({
  config,
  resolvedHost,
  session = { status: "ANONYMOUS" },
}: PublishedStorefrontShellProps) {
  const merchantName = config.merchant?.displayName?.trim() || "Storefront";
  const settings = config.theme?.settings;
  const resolvedTheme = resolveSafeStorefrontTheme(settings);
  const categoryCount = config.categories?.length ?? 0;
  const publishedPageCount = config.publishedPageSlugs?.length ?? 0;

  return (
    <ShopperSessionProvider initialSession={session}>
      <div
        style={resolvedTheme.cssVariables}
        data-layout-preset={resolvedTheme.layoutPreset}
        className="min-h-screen"
      >
        <AppShell
          brandName={merchantName}
          environmentLabel={resolvedHost}
          headerAction={
            <Inline gap="sm">
              <ShopperSessionStatus />
              <Badge tone="success">
                <ShieldCheck className="h-3.5 w-3.5" aria-hidden="true" />
                Published Foundation
              </Badge>
            </Inline>
          }
        >
          <Stack
            gap="lg"
            className="max-w-2xl rounded-[8px] border border-border bg-surface p-6 md:p-8"
          >
            <Stack gap="xs">
              <Text variant="caption">Verified Multi-Tenant Storefront</Text>
              <Heading as="h1" variant="page">
                {merchantName}
              </Heading>
              <Text variant="muted">
                Resolved via signed internal tenant host ({resolvedHost}). Theme preset{" "}
                {config.theme?.presetCode ?? "EDITORIAL_DEFAULT"} active with {categoryCount}{" "}
                categories and {publishedPageCount} published pages. Baseline currency formatting{" "}
                {formatInrFromMinor(0)} ready.
              </Text>
            </Stack>

            <Inline gap="sm">
              <Button variant="primary">Storefront Ready</Button>
              <Button variant="outline">Catalog Foundation</Button>
            </Inline>
          </Stack>
        </AppShell>
      </div>
    </ShopperSessionProvider>
  );
}
