"use client";

import { useState } from "react";
import {
  Alert,
  AvailabilityBadge,
  Badge,
  Breadcrumb,
  Button,
  Checkbox,
  Container,
  Dialog,
  Divider,
  Drawer,
  EmptyState,
  ErrorState,
  Field,
  Grid,
  Heading,
  Inline,
  Input,
  LoadingIndicator,
  MediaFrame,
  PaginationControls,
  PriceDisplay,
  Radio,
  RadioGroup,
  resolveSafeStorefrontTheme,
  Section,
  Select,
  Skeleton,
  Stack,
  Text,
  Textarea,
  TextLink,
  Toast,
} from "@commerceos/ui";

export function UiPreviewShowcase() {
  const [dialogOpen, setDialogOpen] = useState(false);
  const [drawerOpen, setDrawerOpen] = useState(false);
  const [toastOpen, setToastOpen] = useState(true);
  const [customThemeActive, setCustomThemeActive] = useState(false);
  const [pageIndex, setPageIndex] = useState(1);

  const activeTheme = resolveSafeStorefrontTheme(
    customThemeActive
      ? {
          brandName: "Merchant Accent Preview",
          accentColor: "#0F4C5C",
          onAccentColor: "#FFFFFF",
          fontPreset: "INTER",
          layoutPreset: "COMPACT_GRID",
        }
      : {
          brandName: "Platform Default",
          accentColor: "#171717",
          onAccentColor: "#FFFFFF",
          fontPreset: "GEIST",
          layoutPreset: "EDITORIAL",
        },
  );

  return (
    <div
      style={activeTheme.cssVariables}
      data-layout-preset={activeTheme.layoutPreset}
      className="min-h-screen bg-canvas text-ink"
    >
      <header className="border-b border-border bg-surface">
        <Container className="flex flex-wrap items-center justify-between gap-3 py-4">
          <Inline gap="sm">
            <Text as="strong" variant="label">
              CommerceOS UI Primitives
            </Text>
            <Badge tone="neutral">Dev Preview</Badge>
          </Inline>
          <Inline gap="sm">
            <Button
              variant="outline"
              size="sm"
              onClick={() => setCustomThemeActive((prev) => !prev)}
            >
              {customThemeActive ? "Use Platform Theme" : "Preview Accent Theme"}
            </Button>
            <Button variant="primary" size="sm" onClick={() => setDialogOpen(true)}>
              Open Dialog
            </Button>
            <Button variant="secondary" size="sm" onClick={() => setDrawerOpen(true)}>
              Open Drawer
            </Button>
          </Inline>
        </Container>
      </header>

      <main>
        <Section spacing="md">
          <Container>
            <Stack gap="lg">
              <Breadcrumb items={[{ label: "Foundation", href: "/" }, { label: "UI Preview" }]} />

              <Stack gap="xs">
                <Text variant="caption">Typography & Color Tokens</Text>
                <Heading as="h1" variant="display">
                  Editorial Storefront Primitives
                </Heading>
                <Text variant="muted" className="max-w-2xl">
                  Domain-neutral, WCAG 2.2 AA contrast-verified components shared across CommerceOS
                  workspaces.
                </Text>
              </Stack>

              <Divider />

              <Stack gap="sm">
                <Heading as="h2" variant="section">
                  Buttons & Links
                </Heading>
                <Inline gap="sm">
                  <Button variant="primary">Primary Action</Button>
                  <Button variant="secondary">Secondary</Button>
                  <Button variant="outline">Outline</Button>
                  <Button variant="ghost">Ghost</Button>
                  <Button variant="destructive">Destructive</Button>
                  <Button variant="primary" loading loadingText="Submitting">
                    Submit
                  </Button>
                  <Button variant="outline" disabled>
                    Disabled
                  </Button>
                  <TextLink href="/">Return Home</TextLink>
                </Inline>
              </Stack>

              <Divider />

              <Grid columns={2} gap="lg">
                <Stack gap="md" className="rounded-[8px] border border-border bg-surface p-5">
                  <Heading as="h2" variant="card">
                    Accessible Form Controls
                  </Heading>
                  <Field label="Full name" description="As it appears on delivery records" required>
                    <Input name="fullName" autoComplete="name" placeholder="Alex Sharma" />
                  </Field>
                  <Field label="PIN Code" error="Enter a valid 6-digit Indian PIN code" required>
                    <Input
                      name="postalCode"
                      inputMode="numeric"
                      autoComplete="postal-code"
                      defaultValue="5600"
                    />
                  </Field>
                  <Field label="Category">
                    <Select name="category" defaultValue="apparel">
                      <option value="apparel">Apparel</option>
                      <option value="footwear">Footwear</option>
                      <option value="accessories">Accessories</option>
                    </Select>
                  </Field>
                  <Field label="Order note">
                    <Textarea name="note" rows={2} placeholder="Optional delivery instruction" />
                  </Field>
                  <Checkbox
                    label="Accept terms and policy disclosures"
                    description="Required before completing an order"
                  />
                  <RadioGroup legend="Delivery option" required>
                    <Radio
                      name="delivery"
                      value="standard"
                      label="Standard delivery"
                      defaultChecked
                    />
                    <Radio name="delivery" value="express" label="Express delivery" />
                  </RadioGroup>
                </Stack>

                <Stack gap="md">
                  <Stack gap="sm" className="rounded-[8px] border border-border bg-surface p-5">
                    <Heading as="h2" variant="card">
                      Commerce Display & Feedback
                    </Heading>
                    <Inline gap="sm">
                      <AvailabilityBadge state="IN_STOCK" />
                      <AvailabilityBadge state="LOW_STOCK" />
                      <AvailabilityBadge state="OUT_OF_STOCK" />
                    </Inline>
                    <PriceDisplay
                      amountMinor={249900}
                      compareAtMinor={299900}
                      taxNote="incl. taxes"
                    />
                    <Grid columns={2} gap="sm">
                      <MediaFrame alt="Neutral 4:5 media placeholder" ratio="4/5" />
                      <Stack gap="sm">
                        <Skeleton className="aspect-[4/5] w-full" />
                        <LoadingIndicator label="Checking availability" />
                      </Stack>
                    </Grid>
                  </Stack>

                  <Alert tone="info" title="Multi-tenant isolation active">
                    Theme tokens remain scoped to this storefront root without mutating global CSS.
                  </Alert>

                  {toastOpen ? (
                    <Toast
                      tone="success"
                      title="Preview notification"
                      description="Accessible live status toast."
                      onDismiss={() => setToastOpen(false)}
                    />
                  ) : null}

                  <EmptyState
                    title="No matching catalog items"
                    description="Adjust filters or browse all available categories."
                    action={<Button variant="outline">Clear filters</Button>}
                  />

                  <ErrorState
                    title="Temporary connectivity notice"
                    description="Retry your request safely without losing entered details."
                  />
                </Stack>
              </Grid>

              <PaginationControls
                hasPrevious={pageIndex > 1}
                hasNext={pageIndex < 3}
                onPrevious={() => setPageIndex((p) => Math.max(1, p - 1))}
                onNext={() => setPageIndex((p) => Math.min(3, p + 1))}
                pageLabel={`Page ${pageIndex} of 3`}
              />
            </Stack>
          </Container>
        </Section>
      </main>

      <Dialog
        open={dialogOpen}
        onClose={() => setDialogOpen(false)}
        title="Measurement Reference"
        description="Accessible modal with focus trap and Escape dismissal."
        footer={
          <Button variant="primary" onClick={() => setDialogOpen(false)}>
            Close
          </Button>
        }
      >
        <Text variant="bodySm">
          Keyboard focus stays trapped inside this dialog and returns cleanly to the trigger button
          upon closing.
        </Text>
      </Dialog>

      <Drawer
        open={drawerOpen}
        onClose={() => setDrawerOpen(false)}
        title="Catalog Filters"
        description="Responsive slide-over drawer."
        side="right"
        footer={
          <Button variant="primary" onClick={() => setDrawerOpen(false)}>
            Apply
          </Button>
        }
      >
        <Stack gap="sm">
          <Checkbox label="In stock only" />
          <Checkbox label="New arrivals" />
        </Stack>
      </Drawer>
    </div>
  );
}
