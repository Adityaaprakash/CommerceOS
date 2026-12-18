import { fireEvent, render, screen } from "@testing-library/react";
import { describe, expect, it, vi } from "vitest";
import RootLayout, { metadata } from "../app/layout";
import StorefrontError from "../app/error";
import StorefrontNotFound from "../app/not-found";
import StorefrontFoundationPage from "../app/page";

describe("Storefront foundation shell (8A.1)", () => {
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

  it("renders accessible heading, shared UI controls, and workspace contract wiring", () => {
    render(<StorefrontFoundationPage />);
    expect(
      screen.getByRole("heading", {
        level: 1,
        name: "Multi-tenant storefront ready for foundation wiring",
      }),
    ).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Primary Action" })).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Secondary Action" })).toBeInTheDocument();
    expect(screen.getByText(/\/api\/v1/)).toBeInTheDocument();
    expect(screen.getByText(/₹0\.00/)).toBeInTheDocument();
  });

  it("renders safe not-found view without exposing internal configuration", () => {
    render(<StorefrontNotFound />);
    expect(screen.getByRole("heading", { level: 1, name: "Page not found" })).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "Return to storefront" })).toHaveAttribute("href", "/");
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
