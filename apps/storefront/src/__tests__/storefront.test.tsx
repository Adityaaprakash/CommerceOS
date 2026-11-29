import { render, screen } from "@testing-library/react";
import { describe, expect, it } from "vitest";
import StorefrontFoundationPage from "../app/page";

describe("Storefront foundation shell", () => {
  it("renders accessible heading and shared UI controls", () => {
    render(<StorefrontFoundationPage />);
    expect(
      screen.getByRole("heading", {
        level: 1,
        name: "Multi-tenant storefront ready for foundation wiring",
      }),
    ).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Primary Action" })).toBeInTheDocument();
  });
});
