import { render, screen } from "@testing-library/react";
import { describe, expect, it } from "vitest";
import type { StorefrontConfigResponse } from "@commerceos/api-client";
import { PublishedStorefrontShell } from "../components/PublishedStorefrontShell";

const DEMO_CONFIG: StorefrontConfigResponse = {
  merchant: {
    slug: "kitroom",
    displayName: "Kitroom",
  },
  theme: {
    id: "00000000-0000-0000-0000-000000000001",
    presetCode: "EDITORIAL_DEFAULT",
    revision: 1,
    settings: {
      brandName: "Kitroom Apparel",
      accentColor: "#171717",
      onAccentColor: "#FFFFFF",
      fontPreset: "GEIST",
      layoutPreset: "EDITORIAL",
      navigation: [],
      footer: { tagline: "", showPolicyLinks: true },
    },
  },
  publishedPageSlugs: [],
  categories: [],
  filterableAttributes: [],
};

describe("SSR shopper authentication hydration parity (8A.4–8A.5)", () => {
  it("renders authenticated shopper identity directly on initial render without guest flash", () => {
    const { container } = render(
      <PublishedStorefrontShell
        config={DEMO_CONFIG}
        resolvedHost="kitroom.commerceos.local"
        session={{
          status: "AUTHENTICATED",
          shopper: {
            displayName: "Asha Rao",
            emailMasked: "a***@kitroom.example",
            emailVerified: true,
          },
        }}
      />,
    );

    expect(screen.getByTestId("shopper-session-status")).toHaveTextContent("Asha Rao");
    expect(screen.getByRole("button", { name: "Sign out" })).toBeInTheDocument();
    expect(container.innerHTML).not.toContain("csrfToken");
  });

  it("renders guest, expired-session, and auth-unavailable states deterministically", () => {
    const { rerender } = render(
      <PublishedStorefrontShell
        config={DEMO_CONFIG}
        resolvedHost="kitroom.commerceos.local"
        session={{ status: "ANONYMOUS" }}
      />,
    );
    expect(screen.getByTestId("shopper-session-status")).toHaveTextContent("Sign in");
    expect(screen.getByTestId("shopper-session-status")).toHaveAttribute("href", "/auth/login");

    rerender(
      <PublishedStorefrontShell
        config={DEMO_CONFIG}
        resolvedHost="kitroom.commerceos.local"
        session={{ status: "SESSION_EXPIRED" }}
      />,
    );
    expect(screen.getByTestId("shopper-session-status")).toHaveTextContent("Sign in");
    expect(screen.getByTestId("shopper-session-status")).toHaveAttribute(
      "href",
      "/auth/login?reason=expired",
    );

    rerender(
      <PublishedStorefrontShell
        config={DEMO_CONFIG}
        resolvedHost="kitroom.commerceos.local"
        session={{ status: "AUTH_UNAVAILABLE" }}
      />,
    );
    expect(screen.getByTestId("shopper-session-status")).toHaveTextContent("Account unavailable");
  });
});
