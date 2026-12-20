import { fireEvent, render, screen, within } from "@testing-library/react";
import { describe, expect, it } from "vitest";
import { ProductSizeGuide } from "../components/product/ProductSizeGuide";
import {
  adaptSizeGuide,
  convertMeasurement,
  formatMeasurementValue,
} from "../lib/storefront/size-guide";

describe("size-guide conversion and accessible dialog", () => {
  it("converts deterministically between CM and IN without drift using 1 in = 2.54 cm", () => {
    expect(convertMeasurement(100, "CM", "IN")).toBe(39.37);
    expect(convertMeasurement(94, "CM", "IN")).toBe(37.01);
    expect(convertMeasurement(68, "CM", "IN")).toBe(26.77);
    expect(convertMeasurement(10, "IN", "CM")).toBe(25.4);
    expect(convertMeasurement(100, "CM", "CM")).toBe(100);
    expect(formatMeasurementValue(25.4)).toBe("25.4");
    expect(formatMeasurementValue(100)).toBe("100");
    expect(formatMeasurementValue(null)).toBe("—");
  });

  it("rejects empty/invalid schemas and sanitizes markup inside fit notes", () => {
    expect(adaptSizeGuide(null)).toBeNull();
    expect(
      adaptSizeGuide({
        unitDefault: "CM",
        measurements: { columns: [], rows: [] },
      }),
    ).toBeNull();

    const sanitized = adaptSizeGuide({
      unitDefault: "CM",
      measurements: {
        columns: [
          { key: "chest", label: "Chest" },
          { key: "length", label: "Length" },
        ],
        rows: [{ label: "M", values: { chest: 100, length: 70 } }],
      },
      fitNotes: "<script>alert(1)</script>",
    });
    expect(sanitized?.fitNotes).toBeNull();
  });

  it("opens accessible dialog, toggles units via keyboard/click, renders table headers, and restores focus on Escape", () => {
    const model = adaptSizeGuide({
      unitDefault: "CM",
      measurements: {
        columns: [
          { key: "chest", label: "Chest" },
          { key: "length", label: "Length" },
        ],
        rows: [
          { label: "S", values: { chest: 94, length: 68 } },
          { label: "M", values: { chest: 100, length: 70 } },
        ],
      },
      fitNotes: "Athletic regular cut.",
    })!;

    render(<ProductSizeGuide productTitle="Aero Training Knit Top" sizeGuide={model} />);

    const trigger = screen.getByRole("button", { name: /Size guide/i });
    trigger.focus();
    fireEvent.click(trigger);

    const dialog = screen.getByRole("dialog", { name: /Size guide — Aero Training Knit Top/i });
    expect(dialog).toBeInTheDocument();
    expect(within(dialog).getByRole("columnheader", { name: "Chest (cm)" })).toBeInTheDocument();
    expect(within(dialog).getByRole("rowheader", { name: "M" })).toBeInTheDocument();
    expect(within(dialog).getByText("100")).toBeInTheDocument();
    expect(within(dialog).getByText("Athletic regular cut.")).toBeInTheDocument();

    const inButton = within(dialog).getByRole("radio", { name: "in" });
    fireEvent.click(inButton);
    expect(within(dialog).getByRole("columnheader", { name: "Chest (in)" })).toBeInTheDocument();
    expect(within(dialog).getByText("39.37")).toBeInTheDocument();

    // Keyboard toggle back to cm
    fireEvent.keyDown(within(dialog).getByRole("radiogroup", { name: "Measurement unit" }), {
      key: "ArrowLeft",
    });
    expect(within(dialog).getByText("100")).toBeInTheDocument();

    fireEvent.keyDown(dialog, { key: "Escape" });
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    expect(document.activeElement).toBe(trigger);
  });
});
