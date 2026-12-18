import { render, screen } from "@testing-library/react";
import { describe, expect, it } from "vitest";
import {
  StorefrontCatalogSkeleton,
  StorefrontEmptyCatalogState,
} from "../components/storefront/StorefrontStates";

describe("Storefront 8B.1 loading and empty presentation states", () => {
  it("renders accessible loading skeletons without exposing decorative boxes as alerts", () => {
    render(<StorefrontCatalogSkeleton cards={4} showIntro />);
    const status = screen.getByRole("status", { name: "Loading storefront content" });
    expect(status).toHaveAttribute("aria-busy", "true");
  });

  it("renders empty catalog state with safe action CTA and omits unsafe action links", () => {
    const { rerender } = render(
      <StorefrontEmptyCatalogState
        title="No collections published yet"
        description="Published collections will appear here once active."
        actionLabel="Browse products"
        actionHref="/products"
      />,
    );
    expect(screen.getByText("No collections published yet")).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "Browse products" })).toHaveAttribute(
      "href",
      "/products",
    );

    rerender(
      <StorefrontEmptyCatalogState
        title="Empty state"
        description="Unsafe CTA should not render"
        actionLabel="Bad link"
        actionHref="javascript:alert(1)"
      />,
    );
    expect(screen.queryByRole("link", { name: "Bad link" })).not.toBeInTheDocument();
  });
});
