import fs from "node:fs";
import path from "node:path";
import { render, screen } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

const notFoundMock = vi.fn(() => {
  throw new Error("NEXT_NOT_FOUND");
});

vi.mock("next/navigation", () => ({
  notFound: () => notFoundMock(),
}));

import DevUiPreviewPage from "../app/dev/ui-preview/page";

describe("Storefront design system and dev preview gating (8A.2)", () => {
  afterEach(() => {
    vi.unstubAllEnvs();
    notFoundMock.mockClear();
  });

  it("preserves semantic design tokens, border-strong contrast, and reduced-motion rules", () => {
    const tokensCss = fs.readFileSync(
      path.resolve(import.meta.dirname, "../../../../packages/ui/src/styles/tokens.css"),
      "utf8",
    );
    expect(tokensCss).toContain("--cos-canvas: #fafaf8;");
    expect(tokensCss).toContain("--cos-surface: #ffffff;");
    expect(tokensCss).toContain("--cos-border-strong: #85858e;");
    expect(tokensCss).toContain("--cos-focus: #2563eb;");
    expect(tokensCss).toContain("scroll-padding-bottom: 5rem;");
    expect(tokensCss).toContain("@media (prefers-reduced-motion: reduce)");
  });

  it("fails closed on /dev/ui-preview in production when preview flag is unset", () => {
    vi.stubEnv("NODE_ENV", "production");
    vi.stubEnv("STOREFRONT_ALLOW_UI_PREVIEW", "");
    expect(() => DevUiPreviewPage()).toThrow("NEXT_NOT_FOUND");
    expect(notFoundMock).toHaveBeenCalledTimes(1);
  });

  it("renders real UI primitives in non-production preview mode", () => {
    vi.stubEnv("NODE_ENV", "test");
    render(DevUiPreviewPage());
    expect(
      screen.getByRole("heading", { level: 1, name: "Editorial Storefront Primitives" }),
    ).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Open Dialog" })).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Open Drawer" })).toBeInTheDocument();
    expect(screen.getByText("₹2,499.00")).toBeInTheDocument();
  });
});
