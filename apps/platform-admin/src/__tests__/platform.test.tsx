import { render, screen } from "@testing-library/react";
import { MemoryRouter } from "react-router";
import { describe, expect, it } from "vitest";
import { App } from "../App";

describe("Platform admin foundation shell", () => {
  it("renders visually separated platform operator shell", () => {
    render(
      <MemoryRouter>
        <App />
      </MemoryRouter>,
    );

    expect(
      screen.getByRole("heading", { level: 1, name: "Platform administration foundation ready" }),
    ).toBeInTheDocument();
    expect(screen.getByText("Platform Scope")).toBeInTheDocument();
  });
});
