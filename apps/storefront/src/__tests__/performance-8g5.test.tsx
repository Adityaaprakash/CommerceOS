import { render, screen } from "@testing-library/react";
import { describe, expect, it } from "vitest";
import { MediaFrame } from "@commerceos/ui";

describe("Phase 8G.5 — MediaFrame LCP & lazy decoding", () => {
  it("forwards fetchPriority=high for eager LCP images and decoding=async for lazy images", () => {
    const { rerender } = render(
      <MediaFrame
        src="/api/v1/storefront/media/dc04c850-329c-3781-89a8-f7b9cec30d57"
        alt="Primary hero jacket"
        loading="eager"
        fetchPriority="high"
      />,
    );
    const eagerImg = screen.getByRole("img", { name: "Primary hero jacket" });
    expect(eagerImg).toHaveAttribute("loading", "eager");
    expect(eagerImg).toHaveAttribute("fetchpriority", "high");

    rerender(
      <MediaFrame
        src="/api/v1/storefront/media/df5a72aa-9c5f-3fe8-b3a7-2df45ea977e0"
        alt="Secondary card"
        loading="lazy"
      />,
    );
    const lazyImg = screen.getByRole("img", { name: "Secondary card" });
    expect(lazyImg).toHaveAttribute("loading", "lazy");
    expect(lazyImg).toHaveAttribute("decoding", "async");
  });
});
