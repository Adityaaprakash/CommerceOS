import { fireEvent, render, screen } from "@testing-library/react";
import { describe, expect, it, vi } from "vitest";
import type { StorefrontConfigResponse } from "@commerceos/api-client";
import RootLayout, { metadata } from "../app/layout";
import StorefrontError from "../app/error";
import StorefrontNotFound from "../app/not-found";
import { PublishedStorefrontShell } from "../components/PublishedStorefrontShell";
import { StorefrontServiceErrorView } from "../components/StorefrontServiceErrorView";
import { UnavailableStoreView } from "../components/UnavailableStoreView";

const SAMPLE_CONFIG: StorefrontConfigResponse = {
  merchant: {
    slug: "demo-store",
    displayName: "Demo Merchant",
    legalName: "Demo Merchant Pvt Ltd",
    supportEmail: "support@demo.example",
  },
  theme: {
    id: "00000000-0000-0000-0000-000000000001",
    presetCode: "EDITORIAL_DEFAULT",
    revision: 1,
    settings: {
      brandName: "Demo Merchant",
      accentColor: "#0F4C5C",
      onAccentColor: "#FFFFFF",
      fontPreset: "GEIST",
      layoutPreset: "EDITORIAL",
      navigation: [
        { label: "Shop", href: "/products" },
        { label: "Collections", href: "/collections" },
      ],
      footer: {
        tagline: "Demo tagline",
        showPolicyLinks: true,
      },
    },
  },
  publishedPageSlugs: ["about"],
  categories: [],
  filterableAttributes: [],
};

describe("Storefront foundation shell (8A.1–8A.5)", () => {
  it("exports non-indexable base metadata for the foundation shell", () => {
    expect(metadata.title).toEqual({
      default: "CommerceOS Storefront",
      template: "%s | CommerceOS Storefront",
    });
    expect(metadata.robots).toEqual({
      index: false,
      follow: false,
    });
  });

  it("renders root layout wrapper around children", () => {
    const markup = RootLayout({
      children: <div data-testid="layout-child">Shell Child</div>,
    });
    expect(markup.type).toBe("html");
    expect(markup.props.lang).toBe("en");
  });

  it("renders published storefront shell with header, footer, navigation, and scoped theme", () => {
    render(
      <PublishedStorefrontShell config={SAMPLE_CONFIG} resolvedHost="demo.commerceos.local" />,
    );
    expect(screen.getByRole("heading", { level: 1, name: "Demo Merchant" })).toBeInTheDocument();
    expect(screen.getByRole("navigation", { name: "Primary navigation" })).toBeInTheDocument();
    expect(screen.getByRole("contentinfo")).toBeInTheDocument();
    expect(screen.getByText("support@demo.example")).toBeInTheDocument();
  });

  it("renders neutral unavailable-store view without leaking tenant details", () => {
    render(<UnavailableStoreView showHomeLink />);
    expect(
      screen.getByRole("heading", { level: 1, name: "This storefront is currently unavailable" }),
    ).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "Return to storefront" })).toHaveAttribute("href", "/");
  });

  it("renders neutral not-found and service-error views", () => {
    const { unmount } = render(<StorefrontNotFound />);
    expect(
      screen.getByRole("heading", { level: 1, name: "This storefront is currently unavailable" }),
    ).toBeInTheDocument();
    unmount();

    render(<StorefrontServiceErrorView />);
    expect(
      screen.getByRole("heading", { level: 1, name: "Storefront temporarily unavailable" }),
    ).toBeInTheDocument();
  });

  it("renders accessible error boundary and invokes reset without leaking details", () => {
    const reset = vi.fn();
    const err = Object.assign(new Error("Internal backend http://127.0.0.1:8080 secret=abc"), {
      digest: "err-digest-123",
    });
    render(<StorefrontError error={err} reset={reset} />);

    const alert = screen.getByRole("alert");
    expect(alert).toBeInTheDocument();
    expect(alert.textContent).not.toContain("127.0.0.1");
    expect(alert.textContent).not.toContain("secret=abc");
    expect(screen.getByText("Reference: err-digest-123")).toBeInTheDocument();

    fireEvent.click(screen.getByRole("button", { name: "Try again" }));
    expect(reset).toHaveBeenCalledTimes(1);
  });
});
