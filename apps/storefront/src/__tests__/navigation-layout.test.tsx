import { fireEvent, render, screen, within } from "@testing-library/react";
import { describe, expect, it } from "vitest";
import type { StorefrontConfigResponse } from "@commerceos/api-client";
import { StorefrontBrand } from "../components/layout/StorefrontBrand";
import { StorefrontLayout } from "../components/layout/StorefrontLayout";
import {
  buildStorefrontFooterData,
  buildStorefrontNavigation,
  sanitizeStorefrontHref,
} from "../lib/navigation/storefront-navigation";

const KITROOM_CONFIG: StorefrontConfigResponse = {
  merchant: {
    slug: "kitroom",
    displayName: "Kitroom",
    legalName: "Kitroom Apparel Pvt. Ltd.",
    supportEmail: "hello@kitroom.example",
  },
  theme: {
    id: "1",
    presetCode: "EDITORIAL_DEFAULT",
    revision: 1,
    settings: {
      brandName: "Kitroom Apparel",
      accentColor: "#171717",
      onAccentColor: "#FFFFFF",
      fontPreset: "GEIST",
      layoutPreset: "EDITORIAL",
      navigation: [
        { label: "Shop", href: "/products" },
        { label: "Collections", href: "/collections" },
        { label: "Unsafe", href: "javascript:alert(1)" },
        { label: "External", href: "//evil.example" },
      ],
      footer: {
        tagline: "Matchday apparel and custom club prints",
        showPolicyLinks: true,
      },
    },
  },
  publishedPageSlugs: ["about", "privacy-policy"],
  categories: [],
  filterableAttributes: [],
};

const LOOMCRAFT_MINIMAL_CONFIG: StorefrontConfigResponse = {
  merchant: {
    slug: "loomcraft",
    displayName: "Loomcraft Goods Ultra Long Artisan Collective Storefront Name",
  },
  theme: {
    id: "2",
    presetCode: "WARM_CRAFT",
    revision: 1,
    settings: {
      brandName: "Loomcraft Goods Ultra Long Artisan Collective Storefront Name",
      accentColor: "#0F4C5C",
      onAccentColor: "#FFFFFF",
      fontPreset: "INTER",
      layoutPreset: "COMPACT_GRID",
      navigation: [],
      footer: {
        tagline: "",
        showPolicyLinks: false,
      },
    },
  },
  publishedPageSlugs: ["about", "privacy-policy"],
  categories: [{ id: "c1", slug: "canvas-totes", title: "Canvas Totes", depth: 0, sortOrder: 0 }],
  filterableAttributes: [],
};

describe("Storefront navigation sanitization and footer metadata (8A.5)", () => {
  it("sanitizes navigation destinations and rejects unsafe URL schemes", () => {
    expect(sanitizeStorefrontHref("/products")).toBe("/products");
    expect(sanitizeStorefrontHref("javascript:alert(1)")).toBeNull();
    expect(sanitizeStorefrontHref("data:text/html,xss")).toBeNull();
    expect(sanitizeStorefrontHref("//evil.example")).toBeNull();
    expect(sanitizeStorefrontHref("https://evil.example")).toBeNull();

    const nav = buildStorefrontNavigation(KITROOM_CONFIG);
    expect(nav).toEqual([
      { label: "Shop", href: "/products" },
      { label: "Collections", href: "/collections" },
    ]);
  });

  it("falls back to top-level published categories when theme navigation is empty and respects showPolicyLinks", () => {
    const nav = buildStorefrontNavigation(LOOMCRAFT_MINIMAL_CONFIG);
    expect(nav).toEqual([{ label: "Canvas Totes", href: "/products?category=canvas-totes" }]);

    const footer = buildStorefrontFooterData(LOOMCRAFT_MINIMAL_CONFIG);
    expect(footer.publishedPages).toEqual([{ label: "About", href: "/pages/about" }]);
    expect(footer.supportEmail).toBeNull();
  });
});

describe("Responsive storefront header, mobile drawer, and footer (8A.5)", () => {
  it("renders skip-to-content, header landmarks, tenant branding, and footer without fake claims", () => {
    render(
      <StorefrontLayout config={KITROOM_CONFIG} session={{ status: "ANONYMOUS" }}>
        <div>Storefront Body</div>
      </StorefrontLayout>,
    );

    expect(screen.getByRole("link", { name: "Skip to main content" })).toHaveAttribute(
      "href",
      "#main-content",
    );
    expect(screen.getByRole("banner")).toBeInTheDocument();
    expect(screen.getByRole("main")).toHaveAttribute("id", "main-content");
    expect(screen.getByRole("contentinfo")).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "Kitroom Apparel" })).toHaveAttribute("href", "/");
    const primaryNav = screen.getByRole("navigation", { name: "Primary navigation" });
    expect(within(primaryNav).getByRole("link", { name: "Shop" })).toHaveAttribute(
      "href",
      "/products",
    );
    const footerNav = screen.getByRole("navigation", { name: "Footer navigation" });
    expect(within(footerNav).getByRole("link", { name: "Shop" })).toHaveAttribute(
      "href",
      "/products",
    );
    expect(within(footerNav).getByRole("link", { name: "Privacy Policy" })).toHaveAttribute(
      "href",
      "/pages/privacy-policy",
    );
    expect(screen.getByText("hello@kitroom.example")).toBeInTheDocument();
  });

  it("handles mobile navigation drawer opening, Escape dismissal, and focus restoration", () => {
    render(
      <StorefrontLayout
        config={LOOMCRAFT_MINIMAL_CONFIG}
        session={{
          status: "AUTHENTICATED",
          shopper: {
            displayName: "Meera Nair",
            emailMasked: "m***@loomcraft.example",
            emailVerified: true,
          },
        }}
      >
        <div>Body</div>
      </StorefrontLayout>,
    );

    const trigger = screen.getByRole("button", { name: "Open navigation menu" });
    trigger.focus();
    fireEvent.click(trigger);

    const drawer = screen.getByRole("dialog");
    expect(drawer).toHaveAttribute("aria-modal", "true");
    expect(screen.getByRole("navigation", { name: "Mobile navigation" })).toBeInTheDocument();
    expect(screen.getByText(/Signed in as Meera Nair/)).toBeInTheDocument();

    fireEvent.keyDown(document, { key: "Escape" });
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    expect(document.activeElement).toBe(trigger);
    expect(
      screen.getByText("Merchant support contact details are not configured."),
    ).toBeInTheDocument();
  });

  it("supports missing logo fallback and optional logo image rendering", () => {
    const { rerender } = render(<StorefrontBrand brandName="Kitroom Apparel" />);
    expect(screen.queryByRole("img")).not.toBeInTheDocument();

    rerender(<StorefrontBrand brandName="Kitroom Apparel" logoUrl="/logo.svg" />);
    expect(screen.getByRole("img", { name: "Kitroom Apparel" })).toHaveAttribute(
      "src",
      "/logo.svg",
    );
  });

  it("renders Powered by CommerceOS badge unless showPlatformBadge is explicitly false (10E.2)", () => {
    const { rerender } = render(
      <StorefrontLayout
        config={{ ...KITROOM_CONFIG, showPlatformBadge: true }}
        session={{ status: "ANONYMOUS" }}
      >
        <div>Starter</div>
      </StorefrontLayout>,
    );
    expect(screen.getByText("Powered by CommerceOS")).toBeInTheDocument();

    rerender(
      <StorefrontLayout
        config={{ ...KITROOM_CONFIG, showPlatformBadge: false }}
        session={{ status: "ANONYMOUS" }}
      >
        <div>Growth</div>
      </StorefrontLayout>,
    );
    expect(screen.queryByText("Powered by CommerceOS")).not.toBeInTheDocument();

    rerender(
      <StorefrontLayout config={KITROOM_CONFIG} session={{ status: "ANONYMOUS" }}>
        <div>Fallback</div>
      </StorefrontLayout>,
    );
    expect(screen.getByText("Powered by CommerceOS")).toBeInTheDocument();
  });
});
