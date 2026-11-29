import { render, screen } from "@testing-library/react";
import { describe, expect, it } from "vitest";
import { AppShell, Badge, Button } from "../index";

describe("@commerceos/ui primitives", () => {
  it("renders accessible shell landmarks and interactive primitives", () => {
    render(
      <AppShell brandName="CommerceOS" environmentLabel="Foundation">
        <Badge tone="info">Ready</Badge>
        <Button variant="outline">Inspect</Button>
      </AppShell>,
    );

    expect(screen.getByRole("link", { name: "Skip to main content" })).toHaveAttribute(
      "href",
      "#main-content",
    );
    expect(screen.getByRole("main")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Inspect" })).toHaveAttribute("type", "button");
    expect(screen.getByText("Ready")).toBeInTheDocument();
  });
});
