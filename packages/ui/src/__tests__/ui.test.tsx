import * as React from "react";
import { fireEvent, render, screen } from "@testing-library/react";
import { describe, expect, it, vi } from "vitest";
import {
  Alert,
  AppShell,
  AvailabilityBadge,
  Badge,
  Breadcrumb,
  Button,
  Checkbox,
  Container,
  DEFAULT_ACCENT_COLOR,
  DEFAULT_ON_ACCENT_COLOR,
  Dialog,
  Divider,
  Drawer,
  EmptyState,
  ErrorState,
  Field,
  formatMinorCurrency,
  Grid,
  Heading,
  Inline,
  Input,
  LoadingIndicator,
  MediaFrame,
  PaginationControls,
  PriceDisplay,
  PROTECTED_ACCENT_INK_COLOR,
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
  Tooltip,
  VisuallyHidden,
} from "../index";

describe("@commerceos/ui design tokens and theme safety (8A.2)", () => {
  it("applies contrast-safe merchant theme overrides and rejects unsafe or injected values", () => {
    const valid = resolveSafeStorefrontTheme({
      accentColor: "#0f4c5c",
      onAccentColor: "#ffffff",
      fontPreset: "INTER",
      layoutPreset: "COMPACT_GRID",
    });
    expect(valid.accentColor).toBe("#0F4C5C");
    expect(valid.onAccentColor).toBe("#FFFFFF");
    expect(valid.accentInkColor).toBe("#0F4C5C");
    expect(valid.fontPreset).toBe("INTER");
    expect(valid.layoutPreset).toBe("COMPACT_GRID");

    // Low contrast yellow-on-white must fall back safely
    const lowContrast = resolveSafeStorefrontTheme({
      accentColor: "#facc15",
      onAccentColor: "#ffffff",
      fontPreset: "UNKNOWN_FONT",
      layoutPreset: "UNKNOWN_LAYOUT",
    });
    expect(lowContrast.accentColor).toBe(DEFAULT_ACCENT_COLOR);
    expect(lowContrast.onAccentColor).toBe(DEFAULT_ON_ACCENT_COLOR);
    expect(lowContrast.accentInkColor).toBe(PROTECTED_ACCENT_INK_COLOR);
    expect(lowContrast.fontPreset).toBe("GEIST");
    expect(lowContrast.layoutPreset).toBe("EDITORIAL");

    // Arbitrary CSS expression must be rejected
    const injection = resolveSafeStorefrontTheme({
      accentColor: "#171717; background: url(https://evil.example)",
      onAccentColor: "#ffffff",
    });
    expect(injection.accentColor).toBe(DEFAULT_ACCENT_COLOR);
    expect(Object.keys(injection.cssVariables)).not.toContain("--cos-focus");
  });
});

describe("@commerceos/ui layout, typography, buttons, and forms (8A.2)", () => {
  it("renders accessible shell, layout primitives, typography, and buttons", () => {
    render(
      <AppShell brandName="CommerceOS" environmentLabel="Foundation">
        <Container>
          <Section spacing="sm">
            <Stack gap="md">
              <Heading as="h1" variant="display">
                Storefront Typography
              </Heading>
              <Text variant="muted">Editorial description</Text>
              <Inline gap="sm">
                <Badge tone="info">Ready</Badge>
                <Button variant="outline">Inspect</Button>
                <Button variant="primary" loading loadingText="Saving">
                  Save
                </Button>
                <TextLink href="/products">Browse products</TextLink>
              </Inline>
              <Grid columns="commerce">
                <div>Item A</div>
                <div>Item B</div>
              </Grid>
              <Divider />
              <VisuallyHidden>Screen reader context</VisuallyHidden>
            </Stack>
          </Section>
        </Container>
      </AppShell>,
    );

    expect(screen.getByRole("link", { name: "Skip to main content" })).toHaveAttribute(
      "href",
      "#main-content",
    );
    expect(screen.getByRole("heading", { level: 1, name: "Storefront Typography" })).toBeVisible();
    const loadingBtn = screen.getByRole("button", { name: "Saving" });
    expect(loadingBtn).toBeDisabled();
    expect(loadingBtn).toHaveAttribute("aria-busy", "true");
    expect(screen.getByRole("link", { name: "Browse products" })).toHaveAttribute(
      "href",
      "/products",
    );
  });

  it("associates form labels, descriptions, and errors accessibly without blocking paste", () => {
    render(
      <form>
        <Field
          label="Email address"
          description="Used for order updates"
          error="Enter a valid email"
          required
        >
          <Input name="email" autoComplete="email" defaultValue="bad" />
        </Field>
        <Field label="Delivery notes">
          <Textarea name="notes" readOnly defaultValue="Leave at desk" />
        </Field>
        <Field label="Country">
          <Select name="country" defaultValue="IN">
            <option value="IN">India</option>
          </Select>
        </Field>
        <Checkbox label="Subscribe to updates" description="Optional" />
        <RadioGroup legend="Delivery speed" required>
          <Radio name="speed" value="std" label="Standard" defaultChecked />
          <Radio name="speed" value="exp" label="Express" />
        </RadioGroup>
      </form>,
    );

    const emailInput = screen.getByLabelText(/Email address/i);
    expect(emailInput).toBeRequired();
    expect(emailInput).toHaveAttribute("aria-invalid", "true");
    expect(emailInput).toHaveAttribute("autocomplete", "email");
    const describedBy = emailInput.getAttribute("aria-describedby") ?? "";
    expect(describedBy).toContain("-desc");
    expect(describedBy).toContain("-error");
    expect(screen.getByRole("alert")).toHaveTextContent("Enter a valid email");

    const notesInput = screen.getByLabelText("Delivery notes");
    expect(notesInput).toHaveAttribute("readonly");
    expect(screen.getByRole("checkbox", { name: /Subscribe to updates/i })).toBeInTheDocument();
    expect(screen.getByRole("radio", { name: "Standard" })).toBeChecked();
  });
});

describe("@commerceos/ui overlays, feedback, and commerce primitives (8A.2)", () => {
  it("manages dialog focus restoration and escape dismissal", () => {
    function DialogHarness() {
      const [open, setOpen] = React.useState(false);
      return (
        <div>
          <Button onClick={() => setOpen(true)}>Open modal</Button>
          <Dialog
            open={open}
            onClose={() => setOpen(false)}
            title="Size guide"
            description="Chest and length measurements"
            footer={<Button onClick={() => setOpen(false)}>Done</Button>}
          >
            <p>Modal body</p>
          </Dialog>
        </div>
      );
    }

    render(<DialogHarness />);
    const trigger = screen.getByRole("button", { name: "Open modal" });
    trigger.focus();
    fireEvent.click(trigger);

    const dialog = screen.getByRole("dialog", { name: "Size guide" });
    expect(dialog).toHaveAttribute("aria-modal", "true");

    fireEvent.keyDown(document, { key: "Escape" });
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    expect(document.activeElement).toBe(trigger);
  });

  it("supports drawer keyboard closing, tooltip, feedback states, and price formatting", () => {
    const onCloseDrawer = vi.fn();
    const onDismissToast = vi.fn();
    const onPrev = vi.fn();
    const onNext = vi.fn();

    render(
      <div>
        <Drawer open={true} onClose={onCloseDrawer} title="Filters" side="left">
          <p>Drawer content</p>
        </Drawer>
        <Tooltip content="Helpful tip">
          <Button>Info</Button>
        </Tooltip>
        <Alert tone="warning" title="Stock notice">
          Limited units available
        </Alert>
        <Toast title="Saved" description="Preferences updated" onDismiss={onDismissToast} />
        <Skeleton className="h-10 w-10" />
        <LoadingIndicator label="Refreshing" />
        <EmptyState
          title="No items found"
          description="Try clearing active filters."
          action={<Button>Clear filters</Button>}
        />
        <ErrorState title="Could not load" description="Please retry." />
        <Breadcrumb items={[{ label: "Home", href: "/" }, { label: "Apparel" }]} />
        <AvailabilityBadge state="IN_STOCK" />
        <MediaFrame alt="Sample item" ratio="4/5" />
        <PriceDisplay amountMinor={249900} compareAtMinor={299900} taxNote="incl. taxes" />
        <PaginationControls
          hasPrevious={false}
          hasNext={true}
          onPrevious={onPrev}
          onNext={onNext}
          pageLabel="Page 1"
        />
      </div>,
    );

    expect(screen.getByRole("dialog", { name: "Filters" })).toBeInTheDocument();
    fireEvent.keyDown(document, { key: "Escape" });
    expect(onCloseDrawer).toHaveBeenCalledTimes(1);

    fireEvent.click(screen.getByRole("button", { name: "Dismiss notification" }));
    expect(onDismissToast).toHaveBeenCalledTimes(1);

    expect(screen.getByText("In stock")).toBeInTheDocument();
    expect(screen.getByText("₹2,499.00")).toBeInTheDocument();
    expect(screen.getByText("₹2,999.00")).toBeInTheDocument();
    expect(formatMinorCurrency(0)).toBe("₹0.00");
    expect(formatMinorCurrency(123456789)).toBe("₹12,34,567.89");

    const prevBtn = screen.getByRole("button", { name: "Previous" });
    const nextBtn = screen.getByRole("button", { name: "Next" });
    expect(prevBtn).toBeDisabled();
    expect(nextBtn).toBeEnabled();
    fireEvent.click(nextBtn);
    expect(onNext).toHaveBeenCalledTimes(1);
  });
});
