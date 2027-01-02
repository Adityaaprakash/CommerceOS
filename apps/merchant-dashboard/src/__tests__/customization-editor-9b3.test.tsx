import { describe, expect, it, vi } from "vitest";
import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { MemoryRouter } from "react-router";
import type {
  AddonDefinitionResponse,
  ProductAddonsResponse,
  ProductResponse,
  VariantResponse,
  WorkspaceListResponse,
} from "@commerceos/api-client";
import { AppProviders } from "../app/providers/AppProviders";
import { AppRouter } from "../app/routing/AppRouter";
import {
  calculatePreviewPricing,
  isValidAddonCode,
  resolveEffectiveNumberSchema,
  resolveEffectiveTextSchema,
  validateBindingConstraintOverrides,
  validatePreviewNumberValue,
  validatePreviewTextValue,
} from "../features/catalog/validation/addon-validation";
import { MerchantApiError } from "../lib/api/errors";
import type { MerchantApiClient } from "../lib/api/merchant-client";
import { createMerchantQueryClient } from "../lib/query/query-client";
import { createMockMerchantApiClient } from "./auth-test-helpers";

const KITROOM_ID = "11111111-1111-4111-8111-111111111111";

const PRODUCT_PUB: ProductResponse = {
  id: "prod-1",
  title: "Aero Training Knit Top",
  slug: "aero-training-knit-top",
  description: "Lightweight breathable knit.",
  status: "PUBLISHED",
  taxClass: "STANDARD",
  hsnCode: "61091000",
  countryOfOrigin: "IN",
  codAllowed: true,
  version: 3,
  createdAt: "2026-12-01T09:00:00Z",
  updatedAt: "2026-12-02T10:00:00Z",
};

const BASE_VARIANT: VariantResponse = {
  id: "var-base",
  productId: "prod-1",
  sku: "AERO-M",
  optionSignature: "size=m",
  pricePaise: 149900,
  currency: "INR",
  active: true,
  weightG: 220,
  options: [],
  version: 1,
};

const PATCH_SKU_VARIANT: VariantResponse = {
  id: "var-patch",
  productId: "prod-other",
  sku: "PATCH-01",
  optionSignature: "default",
  pricePaise: 9900,
  currency: "INR",
  active: true,
  weightG: 20,
  options: [],
  version: 1,
};

const TEXT_ADDON: AddonDefinitionResponse = {
  id: "addon-text",
  code: "print_name",
  type: "TEXT",
  label: "Print Name",
  pricePaise: 15000,
  currency: "INR",
  active: true,
  validationSchema: {
    minGraphemes: 1,
    maxGraphemes: 14,
    characterClass: "PRINT_LATIN_UPPER_DIGITS",
    uppercaseFold: true,
  },
  version: 2,
};

const NUMBER_ADDON: AddonDefinitionResponse = {
  id: "addon-num",
  code: "print_number",
  type: "NUMBER",
  label: "Print Number",
  pricePaise: 4950,
  currency: "INR",
  active: true,
  validationSchema: {
    minDigits: 1,
    maxDigits: 2,
  },
  version: 1,
};

const COMPONENT_ADDON: AddonDefinitionResponse = {
  id: "addon-comp",
  code: "sleeve_patch",
  type: "OPTION_COMPONENT",
  label: "Sleeve Patch",
  pricePaise: 9900,
  currency: "INR",
  active: true,
  componentVariantId: "var-patch",
  componentSku: "PATCH-01",
  version: 1,
};

const SELF_COMPONENT_ADDON: AddonDefinitionResponse = {
  id: "addon-self",
  code: "self_ref",
  type: "OPTION_COMPONENT",
  label: "Self Variant Option",
  pricePaise: 1000,
  currency: "INR",
  active: true,
  componentVariantId: "var-base",
  componentSku: "AERO-M",
  version: 1,
};

const INITIAL_BINDINGS: ProductAddonsResponse = {
  productId: "prod-1",
  productVersion: 3,
  bindings: [
    {
      addonId: TEXT_ADDON.id,
      code: TEXT_ADDON.code,
      type: "TEXT",
      label: TEXT_ADDON.label,
      pricePaise: TEXT_ADDON.pricePaise,
      currency: "INR",
      active: true,
      componentAvailable: true,
      position: 1,
      constraints: { required: true, maxGraphemesOverride: 12 },
    },
    {
      addonId: NUMBER_ADDON.id,
      code: NUMBER_ADDON.code,
      type: "NUMBER",
      label: NUMBER_ADDON.label,
      pricePaise: NUMBER_ADDON.pricePaise,
      currency: "INR",
      active: true,
      componentAvailable: true,
      position: 2,
      constraints: { required: false },
    },
  ],
};

function makeWorkspaces(readOnly = false): WorkspaceListResponse {
  return {
    workspaces: [
      {
        tenantId: KITROOM_ID,
        name: "Kitroom",
        slug: "kitroom",
        systemRole: readOnly ? "FULFILMENT" : "CATALOG",
        effectivePermissions: readOnly ? ["CATALOG_READ"] : ["CATALOG_READ", "CATALOG_WRITE"],
        extraPermissions: [],
        mfaMandatory: true,
      },
    ],
  };
}

function renderAtPath(apiClient: MerchantApiClient, initialPath: string) {
  return render(
    <MemoryRouter initialEntries={[initialPath]}>
      <AppProviders apiClient={apiClient} queryClient={createMerchantQueryClient()}>
        <AppRouter />
      </AppProviders>
    </MemoryRouter>,
  );
}

describe("addon-validation helpers (Phase 9B.3)", () => {
  it("validates addon codes according to closed lowercase schema", () => {
    expect(isValidAddonCode("print_name")).toBe(true);
    expect(isValidAddonCode("gift-note-2")).toBe(true);
    expect(isValidAddonCode("UpperCase")).toBe(true); // Zod schema trims + lowercases to match backend
    expect(isValidAddonCode("bad code!")).toBe(false);
    expect(isValidAddonCode("x")).toBe(false);
  });

  it("intersects definition policies and binding overrides without widening", () => {
    const effText = resolveEffectiveTextSchema(
      {
        minGraphemes: 2,
        maxGraphemes: 16,
        characterClass: "LATIN_ALPHANUMERIC_BASIC",
        uppercaseFold: false,
      },
      { maxGraphemesOverride: 10, characterClassOverride: "PRINT_LATIN_UPPER_DIGITS" },
    );
    expect(effText).toEqual({
      minGraphemes: 2,
      maxGraphemes: 10,
      characterClass: "PRINT_LATIN_UPPER_DIGITS",
      uppercaseFold: false,
    });

    const widenedText = resolveEffectiveTextSchema(
      {
        minGraphemes: 2,
        maxGraphemes: 12,
        characterClass: "PRINT_LATIN_UPPER_DIGITS",
        uppercaseFold: true,
      },
      { maxGraphemesOverride: 20, characterClassOverride: "UNICODE_LETTERS_MARKS_DIGITS_BASIC" },
    );
    expect(widenedText.maxGraphemes).toBe(12);
    expect(widenedText.characterClass).toBe("PRINT_LATIN_UPPER_DIGITS");

    const effNum = resolveEffectiveNumberSchema(
      { minDigits: 1, maxDigits: 2 },
      { minDigitsOverride: 2 },
    );
    expect(effNum).toEqual({ minDigits: 2, maxDigits: 2 });

    expect(validateBindingConstraintOverrides(TEXT_ADDON, { maxGraphemesOverride: 20 })).toMatch(
      /between 1 and 14/i,
    );
    expect(
      validateBindingConstraintOverrides(TEXT_ADDON, {
        characterClassOverride: "UNICODE_LETTERS_MARKS_DIGITS_BASIC",
      }),
    ).toMatch(/cannot be broader/i);
    expect(
      validateBindingConstraintOverrides(NUMBER_ADDON, {
        minDigitsOverride: 2,
        maxDigitsOverride: 1,
      }),
    ).toMatch(/between 2 and 2/i);
  });

  it("validates preview text (uppercase fold, BiDi rejection) and preserves leading zero numbers", () => {
    const folded = validatePreviewTextValue("rahul", {
      minGraphemes: 1,
      maxGraphemes: 12,
      characterClass: "PRINT_LATIN_UPPER_DIGITS",
      uppercaseFold: true,
    });
    expect(folded).toEqual({ ok: true, normalized: "RAHUL" });

    const bidi = validatePreviewTextValue("AB\u202ECD", {
      minGraphemes: 1,
      maxGraphemes: 12,
      characterClass: "UNICODE_LETTERS_MARKS_DIGITS_BASIC",
      uppercaseFold: false,
    });
    expect(bidi.ok).toBe(false);

    const zeroSeven = validatePreviewNumberValue("07", { minDigits: 1, maxDigits: 2 });
    expect(zeroSeven).toEqual({ ok: true, normalized: "07" });

    const badNum = validatePreviewNumberValue("7.0", { minDigits: 1, maxDigits: 2 });
    expect(badNum.ok).toBe(false);
  });

  it("distinguishes base, mandatory, and selected optional pricing with checked BigInt math", () => {
    const bindings = [
      ...(INITIAL_BINDINGS.bindings ?? []),
      {
        addonId: "addon-free",
        code: "bag_tag",
        type: "TEXT" as const,
        label: "Bag Tag",
        pricePaise: 0,
        currency: "INR",
        active: true,
        componentAvailable: true,
        constraints: { required: true },
      },
      {
        addonId: "addon-inactive",
        code: "old_opt",
        type: "TEXT" as const,
        label: "Inactive Option",
        pricePaise: 99900,
        currency: "INR",
        active: false,
        componentAvailable: false,
        constraints: { required: true },
      },
    ];

    const summary = calculatePreviewPricing(149900, bindings, new Set(["addon-num"]));
    expect(summary).toEqual({
      basePricePaise: 149900,
      mandatoryTotalPaise: 15000,
      optionalSelectedTotalPaise: 4950,
      configuredTotalPaise: 169850,
      overflowed: false,
    });

    const overflow = calculatePreviewPricing(
      Number.MAX_SAFE_INTEGER,
      bindings,
      new Set(["addon-num"]),
    );
    expect(overflow.overflowed).toBe(true);
  });
});

describe("ProductCustomizationSection & AddonDefinitionDialog (Phase 9B.3)", () => {
  it("excludes self-components, reorders/binds add-ons, warns on dirty tab switch, and saves with If-Match", async () => {
    const calls: { path: string; method: string; ifMatch?: number | string; body?: unknown }[] = [];
    let currentBindings: ProductAddonsResponse = INITIAL_BINDINGS;

    const apiClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => makeWorkspaces()),
      request: vi.fn(
        async (
          path: string,
          opts: { method: string; ifMatchVersion?: number | string; body?: unknown },
        ) => {
          calls.push({ path, method: opts.method, ifMatch: opts.ifMatchVersion, body: opts.body });
          if (path === "/merchant/products/prod-1" && opts.method === "GET") {
            return PRODUCT_PUB;
          }
          if (path === "/merchant/products/prod-1/addons" && opts.method === "GET") {
            return currentBindings;
          }
          if (path === "/merchant/products/prod-1/addons" && opts.method === "PUT") {
            const req = opts.body as {
              bindings: { addonId: string; constraints: Record<string, unknown> }[];
            };
            currentBindings = {
              productId: "prod-1",
              productVersion: 4,
              bindings: req.bindings.map((b, idx) => ({
                addonId: b.addonId,
                code:
                  b.addonId === COMPONENT_ADDON.id
                    ? COMPONENT_ADDON.code
                    : b.addonId === NUMBER_ADDON.id
                      ? NUMBER_ADDON.code
                      : TEXT_ADDON.code,
                type:
                  b.addonId === COMPONENT_ADDON.id
                    ? "OPTION_COMPONENT"
                    : b.addonId === NUMBER_ADDON.id
                      ? "NUMBER"
                      : "TEXT",
                label:
                  b.addonId === COMPONENT_ADDON.id
                    ? COMPONENT_ADDON.label
                    : b.addonId === NUMBER_ADDON.id
                      ? NUMBER_ADDON.label
                      : TEXT_ADDON.label,
                pricePaise:
                  b.addonId === COMPONENT_ADDON.id
                    ? COMPONENT_ADDON.pricePaise
                    : b.addonId === NUMBER_ADDON.id
                      ? NUMBER_ADDON.pricePaise
                      : TEXT_ADDON.pricePaise,
                currency: "INR",
                active: true,
                componentAvailable: true,
                position: idx + 1,
                constraints: b.constraints,
              })),
            };
            return currentBindings;
          }
          if (path.startsWith("/merchant/addons") && opts.method === "GET") {
            return {
              items: [TEXT_ADDON, NUMBER_ADDON, COMPONENT_ADDON, SELF_COMPONENT_ADDON],
              hasMore: false,
            };
          }
          if (path === "/merchant/products/prod-1/variants" && opts.method === "GET") {
            return { items: [BASE_VARIANT] };
          }
          return { items: [], hasMore: false };
        },
      ) as never,
    });

    const { unmount } = renderAtPath(apiClient, "/products/prod-1");
    await screen.findByRole(
      "heading",
      { level: 1, name: "Aero Training Knit Top" },
      { timeout: 10000 },
    );
    fireEvent.click(screen.getByRole("tab", { name: "Customization" }));
    expect((await screen.findAllByText("Print Name")).length).toBeGreaterThanOrEqual(1);

    // Self-component variant option must NOT appear in bind select
    const bindSelect = screen.getByLabelText(/Bind existing add-on definition/i);
    expect(within(bindSelect).queryByText(/Self Variant Option/i)).not.toBeInTheDocument();
    expect(within(bindSelect).getByText(/Sleeve Patch/i)).toBeInTheDocument();

    // Bind Sleeve Patch and move Print Number above Print Name
    fireEvent.change(bindSelect, { target: { value: COMPONENT_ADDON.id } });
    fireEvent.click(screen.getByRole("button", { name: "Bind add-on" }));
    fireEvent.click(screen.getByRole("button", { name: "Move Print Number up" }));

    // Dirty customization tab switch warns with contextual copy
    fireEvent.click(screen.getByRole("tab", { name: "Details" }));
    const confirmDialog = await screen.findByRole("dialog");
    expect(
      within(confirmDialog).getByText("Discard unsaved customization changes?"),
    ).toBeInTheDocument();
    fireEvent.click(within(confirmDialog).getByRole("button", { name: "Cancel" }));

    // Live shopper preview checks uppercase fold, leading zero "07", and pricing breakdown
    fireEvent.change(screen.getByPlaceholderText("Try entering customization text…"), {
      target: { value: "rahul" },
    });
    expect(await screen.findByText("RAHUL")).toBeInTheDocument();
    fireEvent.change(screen.getByPlaceholderText('e.g., "07"'), {
      target: { value: "07" },
    });
    expect(screen.getByText("₹1,499.00")).toBeInTheDocument();
    expect(screen.getByText("₹150.00")).toBeInTheDocument();
    expect(screen.getByText("₹49.50")).toBeInTheDocument();
    expect(screen.getByText("₹1,698.50")).toBeInTheDocument();

    fireEvent.click(screen.getByRole("button", { name: "Save bindings" }));
    await screen.findByText("Customization bindings saved");
    const putCall = calls.find((c) => c.method === "PUT" && c.path.endsWith("/addons"));
    expect(putCall?.ifMatch).toBe(3);
    expect(
      (putCall?.body as { bindings: { addonId: string }[] }).bindings.map((b) => b.addonId),
    ).toEqual([NUMBER_ADDON.id, TEXT_ADDON.id, COMPONENT_ADDON.id]);
    unmount();
  }, 15000);

  it("handles 412 reload recovery, immutable code/type on edit, and 403 entitlement notice preserving form state", async () => {
    const apiClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => makeWorkspaces()),
      request: vi.fn(async (path: string, opts: { method: string; body?: unknown }) => {
        if (path === "/merchant/products/prod-1" && opts.method === "GET") return PRODUCT_PUB;
        if (path === "/merchant/products/prod-1/addons" && opts.method === "GET") {
          return INITIAL_BINDINGS;
        }
        if (path === "/merchant/products/prod-1/addons" && opts.method === "PUT") {
          throw new MerchantApiError({
            kind: "PRECONDITION_FAILED",
            status: 412,
            code: "PRECONDITION_FAILED",
            title: "Precondition failed",
            detail: "Version mismatch",
          });
        }
        if (path.startsWith("/merchant/addons") && opts.method === "GET") {
          return { items: [TEXT_ADDON, NUMBER_ADDON], hasMore: false };
        }
        if (path === "/merchant/addons" && opts.method === "POST") {
          throw new MerchantApiError({
            kind: "FORBIDDEN",
            status: 403,
            code: "FORBIDDEN",
            title: "Access denied",
            detail: "Entitlement verification failed: feature access is not granted",
          });
        }
        if (path === "/merchant/addons/addon-text" && opts.method === "PATCH") {
          const patch = opts.body as { label: string; pricePaise: number };
          return {
            ...TEXT_ADDON,
            label: patch.label,
            pricePaise: patch.pricePaise,
            version: 3,
          };
        }
        if (path === "/merchant/products/prod-1/variants") {
          return { items: [BASE_VARIANT] };
        }
        if (path.startsWith("/merchant/products?")) {
          return {
            items: [{ ...PRODUCT_PUB, id: "prod-other", title: "Patch Pack" }],
            hasMore: false,
          };
        }
        if (path === "/merchant/products/prod-other/variants") {
          return { items: [PATCH_SKU_VARIANT] };
        }
        return { items: [], hasMore: false };
      }) as never,
    });

    const { unmount } = renderAtPath(apiClient, "/products/prod-1");
    await screen.findByRole(
      "heading",
      { level: 1, name: "Aero Training Knit Top" },
      { timeout: 10000 },
    );
    fireEvent.click(screen.getByRole("tab", { name: "Customization" }));
    expect((await screen.findAllByText("Print Name")).length).toBeGreaterThanOrEqual(1);

    // Trigger 412 on PUT save
    fireEvent.click(screen.getByRole("button", { name: "Move Print Number up" }));
    fireEvent.click(screen.getByRole("button", { name: "Save bindings" }));
    await screen.findByText("Product was updated elsewhere");
    expect(screen.getByRole("button", { name: "Reload latest" })).toBeInTheDocument();

    // Open Manage add-on definitions: test 403 entitlement preserves form values
    fireEvent.click(screen.getByRole("button", { name: "Manage add-on definitions" }));
    const dialog = await screen.findByRole("dialog");
    fireEvent.change(within(dialog).getByLabelText(/^Add-on code/i), {
      target: { value: "gift_note" },
    });
    fireEvent.change(within(dialog).getByLabelText(/^Display label/i), {
      target: { value: "Gift Note" },
    });
    fireEvent.change(within(dialog).getByLabelText(/^Price \(INR\)/i), {
      target: { value: "49.50" },
    });
    fireEvent.click(within(dialog).getByRole("button", { name: "Create add-on" }));

    await within(dialog).findByText("Add-on creation restricted by plan or workspace policy");
    expect(within(dialog).getByLabelText(/^Add-on code/i)).toHaveValue("gift_note");
    expect(within(dialog).getByLabelText(/^Display label/i)).toHaveValue("Gift Note");
    expect(within(dialog).getByLabelText(/^Price \(INR\)/i)).toHaveValue("49.50");

    // Edit existing definition: code and type locked, uppercaseFold resets when switching class
    fireEvent.click(within(dialog).getAllByRole("button", { name: /^Edit$/ })[0]!);
    expect(within(dialog).getByLabelText(/^Add-on code/i)).toBeDisabled();
    expect(within(dialog).getByLabelText(/^Add-on type/i)).toBeDisabled();
    fireEvent.change(within(dialog).getByLabelText(/Character class policy/i), {
      target: { value: "LATIN_ALPHANUMERIC_BASIC" },
    });
    expect(
      within(dialog).getByLabelText(/Fold lowercase ASCII letters to uppercase/i),
    ).not.toBeChecked();
    fireEvent.change(within(dialog).getByLabelText(/^Price \(INR\)/i), {
      target: { value: "175.00" },
    });
    fireEvent.click(within(dialog).getByRole("button", { name: "Save add-on" }));
    await within(dialog).findByText("Add-on updated");
    unmount();
  });

  it("hides mutation controls for CATALOG_READ-only roles", async () => {
    const apiClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => makeWorkspaces(true)),
      request: vi.fn(async (path: string) => {
        if (path === "/merchant/products/prod-1") return PRODUCT_PUB;
        if (path === "/merchant/products/prod-1/addons") return INITIAL_BINDINGS;
        if (path.startsWith("/merchant/addons")) {
          return { items: [TEXT_ADDON, NUMBER_ADDON], hasMore: false };
        }
        if (path.endsWith("/variants")) return { items: [BASE_VARIANT] };
        return { items: [], hasMore: false };
      }) as never,
    });

    const { unmount } = renderAtPath(apiClient, "/products/prod-1");
    await screen.findByRole(
      "heading",
      { level: 1, name: "Aero Training Knit Top" },
      { timeout: 10000 },
    );
    fireEvent.click(screen.getByRole("tab", { name: "Customization" }));
    expect((await screen.findAllByText("Print Name")).length).toBeGreaterThanOrEqual(1);
    expect(screen.queryByRole("button", { name: "Save bindings" })).not.toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Bind add-on" })).not.toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Move Print Number up" })).not.toBeInTheDocument();

    fireEvent.click(screen.getByRole("button", { name: "Manage add-on definitions" }));
    const dialog = await screen.findByRole("dialog");
    await waitFor(() => {
      expect(
        within(dialog).queryByRole("button", { name: "Create add-on" }),
      ).not.toBeInTheDocument();
      expect(within(dialog).queryByRole("button", { name: /^Edit$/ })).not.toBeInTheDocument();
    });
    unmount();
  });
});
