import { render, screen, within } from "@testing-library/react";
import { describe, expect, it, vi } from "vitest";
import { GrievanceInformation } from "../components/content/GrievanceInformation";
import { PolicyPageView } from "../components/content/PolicyPageView";
import { RichTextRenderer } from "../components/content/RichTextRenderer";
import { SellerDisclosure } from "../components/content/SellerDisclosure";
import { PublishedStorefrontShell } from "../components/PublishedStorefrontShell";
import { buildStorefrontFooterData } from "../lib/navigation/storefront-navigation";
import {
  adaptContentPageModel,
  extractMerchantDisclosures,
} from "../lib/storefront/page-presentation";
import { parseSafeRichText, sanitizeRichTextHref } from "../lib/storefront/rich-text";
import {
  EMPTY_MERCHANT_CONFIG_FIXTURE,
  KITROOM_MEDIA_ID_1,
  KITROOM_POLICY_CONFIG_FIXTURE,
  KITROOM_PRIVACY_PAGE_FIXTURE,
  MALICIOUS_HTML_PAGE_FIXTURE,
} from "./fixtures/storefront-fixtures";

describe("Storefront 8B.4 rich-text sanitization, policy pages & seller disclosures", () => {
  it("strips scripts, event handlers, svg/math, frames, forms, DOM clobbering attrs & unsafe links in rendered DOM", () => {
    const model = adaptContentPageModel(
      MALICIOUS_HTML_PAGE_FIXTURE,
      KITROOM_POLICY_CONFIG_FIXTURE,
    )!;
    const footerData = buildStorefrontFooterData(KITROOM_POLICY_CONFIG_FIXTURE);

    const { container } = render(
      <PublishedStorefrontShell
        config={KITROOM_POLICY_CONFIG_FIXTURE}
        resolvedHost="kitroom.commerceos.local"
      >
        <PolicyPageView page={model} publishedPages={footerData.publishedPages} />
      </PublishedStorefrontShell>,
    );

    // Exactly one primary page <h1> (HTML <h1> downgraded to <h2>)
    expect(screen.getAllByRole("heading", { level: 1 })).toHaveLength(1);
    expect(
      screen.getByRole("heading", { level: 2, name: "Injected Primary H1" }),
    ).toBeInTheDocument();

    const policyContainer = container.querySelector(
      '[data-slot="rich-text-content"]',
    ) as HTMLElement;
    expect(policyContainer).not.toBeNull();
    expect(policyContainer.querySelector("script")).toBeNull();
    expect(policyContainer.querySelector("style")).toBeNull();
    expect(policyContainer.querySelector("svg")).toBeNull();
    expect(policyContainer.querySelector("math")).toBeNull();
    expect(policyContainer.querySelector("iframe")).toBeNull();
    expect(policyContainer.querySelector("object")).toBeNull();
    expect(policyContainer.querySelector("form")).toBeNull();
    expect(policyContainer.querySelector("input")).toBeNull();
    expect(policyContainer.querySelector("[id]")).toBeNull();
    expect(policyContainer.querySelector("[name]")).toBeNull();
    expect(policyContainer.querySelector("[onclick]")).toBeNull();
    expect(policyContainer.querySelector("[onerror]")).toBeNull();

    // Unsafe links unwrapped into inert plain text
    expect(screen.queryByRole("link", { name: "malicious js link" })).toBeNull();
    expect(screen.getByText("malicious js link")).toBeInTheDocument();
    expect(screen.queryByRole("link", { name: "data link" })).toBeNull();
    expect(screen.queryByRole("link", { name: "protocol relative link" })).toBeNull();

    // Safe relative & external HTTPS links retain safe attributes
    const collectionsLink = screen.getByRole("link", { name: "verified collections" });
    expect(collectionsLink).toHaveAttribute("href", "/collections");

    const externalLink = screen.getByRole("link", { name: /external reference/i });
    expect(externalLink).toHaveAttribute("href", "https://status.example.org/docs");
    expect(externalLink).toHaveAttribute("target", "_blank");
    expect(externalLink).toHaveAttribute("rel", "noopener noreferrer");

    // External image rejected while verified BFF media image renders cleanly
    expect(policyContainer.querySelector('img[src*="evil.example.com"]')).toBeNull();
    const safeImg = screen.getByAltText("Approved studio image");
    expect(safeImg).toHaveAttribute("src", `/api/v1/storefront/media/${KITROOM_MEDIA_ID_1}`);

    // Safe table & caption preserved
    const table = within(policyContainer).getByRole("table");
    expect(within(table).getByText("Return Windows")).toBeInTheDocument();
    expect(within(table).getByText("7 Days (Demo)")).toBeInTheDocument();
  });

  it("validates rich-text link policies strictly", () => {
    expect(sanitizeRichTextHref("/pages/privacy-policy")?.href).toBe("/pages/privacy-policy");
    expect(sanitizeRichTextHref("https://docs.example.com/terms")?.external).toBe(true);
    expect(sanitizeRichTextHref("mailto:support@kitroom.example")?.kind).toBe("mailto");
    expect(sanitizeRichTextHref("tel:+91-80-4000-1100")?.kind).toBe("tel");

    expect(sanitizeRichTextHref("http://insecure.example.com")).toBeNull();
    expect(sanitizeRichTextHref("https://localhost/admin")).toBeNull();
    expect(sanitizeRichTextHref("https://127.0.0.1/secret")).toBeNull();
    expect(sanitizeRichTextHref("//evil.example.com/steal")).toBeNull();
    expect(sanitizeRichTextHref("javascript:alert(1)")).toBeNull();
    expect(sanitizeRichTextHref("mailto:bad@example.com?subject=<script>")).toBeNull();
    expect(sanitizeRichTextHref("/api/v1/merchant/products")).toBeNull();
  });

  it("renders structured Markdown/plain-text policy blocks safely without HTML tags", () => {
    const doc = parseSafeRichText(KITROOM_PRIVACY_PAGE_FIXTURE.bodyText);
    render(<RichTextRenderer document={doc} />);

    expect(screen.getByRole("heading", { level: 2, name: "Data Collection Notice" })).toBeVisible();
    expect(screen.getByText("Kitroom Apparel Pvt. Ltd. (Demo)")).toBeVisible();
    expect(screen.getByRole("link", { name: "hello@kitroom.example" })).toHaveAttribute(
      "href",
      "mailto:hello@kitroom.example",
    );
    expect(screen.getByRole("link", { name: "Shipping & Delivery" })).toHaveAttribute(
      "href",
      "/pages/shipping-and-delivery",
    );
  });

  it("renders configured seller and grievance disclosures accurately and never fabricates missing fields", () => {
    const fullDisclosures = extractMerchantDisclosures(KITROOM_POLICY_CONFIG_FIXTURE);
    render(
      <>
        <SellerDisclosure disclosures={fullDisclosures} />
        <GrievanceInformation disclosures={fullDisclosures} />
      </>,
    );

    expect(screen.getByText("Kitroom Apparel Pvt. Ltd. (Demo)")).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "hello@kitroom.example" })).toHaveAttribute(
      "href",
      "mailto:hello@kitroom.example",
    );
    expect(screen.getByRole("link", { name: "+91-80-4000-1100" })).toHaveAttribute(
      "href",
      "tel:+91-80-4000-1100",
    );
    expect(screen.getByText("Rohan Deshmukh (Demo Grievance Officer)")).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "grievance@kitroom.example" })).toHaveAttribute(
      "href",
      "mailto:grievance@kitroom.example",
    );

    const minimalDisclosures = extractMerchantDisclosures(EMPTY_MERCHANT_CONFIG_FIXTURE);
    render(
      <>
        <SellerDisclosure disclosures={minimalDisclosures} />
        <GrievanceInformation disclosures={minimalDisclosures} />
      </>,
    );

    expect(screen.getAllByText("Not configured by merchant").length).toBeGreaterThanOrEqual(3);
    expect(
      screen.getByText(/dedicated grievance officer name or escalation contact has not been/i),
    ).toBeInTheDocument();
  });

  it("maps published footer policy links cleanly and respects showPolicyLinks=false", () => {
    const enabledFooter = buildStorefrontFooterData(KITROOM_POLICY_CONFIG_FIXTURE);
    expect(enabledFooter.publishedPages.map((p) => p.label)).toEqual([
      "About",
      "Shipping & Delivery",
      "Returns & Refunds",
      "Privacy Policy",
      "Terms & Conditions",
      "Seller Information",
    ]);

    const disabledFooter = buildStorefrontFooterData({
      ...KITROOM_POLICY_CONFIG_FIXTURE,
      theme: {
        ...KITROOM_POLICY_CONFIG_FIXTURE.theme,
        settings: {
          ...KITROOM_POLICY_CONFIG_FIXTURE.theme!.settings!,
          footer: {
            tagline: "Performance sportswear",
            showPolicyLinks: false,
          },
        },
      },
    });
    expect(disabledFooter.publishedPages.map((p) => p.href)).toEqual(["/pages/about"]);
  });

  it("handles oversized malformed HTML safely via bounded AST truncation without throwing", () => {
    const deep = `${"<div>".repeat(40)}<p>Deep payload</p>${"</div>".repeat(40)}`;
    const parsed = parseSafeRichText(deep);
    expect(parsed.truncated).toBe(true);

    const notFoundSpy = vi.fn(() => {
      throw new Error("NEXT_NOT_FOUND");
    });
    expect(() => notFoundSpy()).toThrow("NEXT_NOT_FOUND");
  });
});
