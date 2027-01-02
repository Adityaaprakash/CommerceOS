import { describe, expect, it, vi } from "vitest";
import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { MemoryRouter } from "react-router";
import type {
  AttributeResponse,
  CategoryResponse,
  ProductResponse,
  VariantResponse,
  WorkspaceListResponse,
} from "@commerceos/api-client";
import { AppProviders } from "../app/providers/AppProviders";
import { AppRouter } from "../app/routing/AppRouter";
import {
  buildVariantMatrix,
  computeOptionSignature,
} from "../features/catalog/validation/catalog-validation";
import { MerchantApiError } from "../lib/api/errors";
import type { MerchantApiClient } from "../lib/api/merchant-client";
import { createMerchantQueryClient } from "../lib/query/query-client";
import { createMockMerchantApiClient } from "./auth-test-helpers";

const KITROOM_ID = "11111111-1111-4111-8111-111111111111";

const DRAFT_PRODUCT: ProductResponse = {
  id: "prod-draft",
  title: "Away Matchday Jersey",
  slug: "away-matchday-jersey",
  description: "Breathable polyester knit.",
  status: "DRAFT",
  taxClass: "STANDARD",
  hsnCode: "61091000",
  countryOfOrigin: "IN",
  codAllowed: true,
  version: 2,
  createdAt: "2026-12-01T09:00:00Z",
  updatedAt: "2026-12-02T10:00:00Z",
};

const PUBLISHED_PRODUCT: ProductResponse = {
  ...DRAFT_PRODUCT,
  id: "prod-pub",
  title: "Home Jersey",
  slug: "home-jersey",
  status: "PUBLISHED",
  publishedAt: "2026-12-03T10:00:00Z",
  version: 4,
};

const SIZE_ATTR: AttributeResponse = {
  id: "attr-size",
  code: "size",
  label: "Size",
  type: "SELECT",
  variantAxis: true,
  filterable: true,
  version: 1,
  values: [
    { id: "val-m", code: "m", label: "Medium", sortOrder: 0, version: 1 },
    { id: "val-l", code: "l", label: "Large", sortOrder: 1, version: 1 },
  ],
};

const COLOR_ATTR: AttributeResponse = {
  id: "attr-color",
  code: "color",
  label: "Color",
  type: "SELECT",
  variantAxis: true,
  filterable: true,
  version: 1,
  values: [{ id: "val-blk", code: "blk", label: "Black", sortOrder: 0, version: 1 }],
};

const MATERIAL_ATTR: AttributeResponse = {
  id: "attr-mat",
  code: "material",
  label: "Material",
  type: "SELECT",
  variantAxis: false,
  filterable: true,
  version: 1,
  values: [{ id: "val-cot", code: "cotton", label: "Cotton", sortOrder: 0, version: 1 }],
};

const CATEGORY_APPAREL: CategoryResponse = {
  id: "cat-1",
  slug: "match-kits",
  title: "Match Kits",
  sortOrder: 0,
  active: true,
  effectiveActive: true,
  version: 1,
};

const EXISTING_VARIANT: VariantResponse = {
  id: "var-1",
  productId: "prod-draft",
  sku: "AWAY-M-BLK",
  optionSignature: computeOptionSignature([
    { attributeId: "attr-size", attributeValueId: "val-m" },
    { attributeId: "attr-color", attributeValueId: "val-blk" },
  ]),
  pricePaise: 149950,
  compareAtPaise: 199900,
  currency: "INR",
  active: true,
  weightG: 240,
  options: [
    {
      attributeId: "attr-size",
      attributeCode: "size",
      attributeLabel: "Size",
      attributeValueId: "val-m",
      valueCode: "m",
      valueLabel: "Medium",
    },
    {
      attributeId: "attr-color",
      attributeCode: "color",
      attributeLabel: "Color",
      attributeValueId: "val-blk",
      valueCode: "blk",
      valueLabel: "Black",
    },
  ],
  version: 1,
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

describe("catalog-validation helpers", () => {
  it("computes canonical sorted signatures and deterministic variant matrix combinations", () => {
    const sigA = computeOptionSignature([
      { attributeId: "attr-size", attributeValueId: "val-m" },
      { attributeId: "attr-color", attributeValueId: "val-blk" },
    ]);
    const sigB = computeOptionSignature([
      { attributeId: "attr-color", attributeValueId: "val-blk" },
      { attributeId: "attr-size", attributeValueId: "val-m" },
    ]);
    expect(sigA).toBe(sigB);

    const { candidates, truncated } = buildVariantMatrix(
      [
        { attribute: SIZE_ATTR, values: SIZE_ATTR.values ?? [] },
        { attribute: COLOR_ATTR, values: COLOR_ATTR.values ?? [] },
      ],
      "AWAY",
    );
    expect(truncated).toBe(false);
    expect(candidates).toHaveLength(2);
    expect(candidates[0]?.skuSuggestion).toBe("AWAY-M-BLK");
    expect(candidates[1]?.skuSuggestion).toBe("AWAY-L-BLK");
  });
});

describe("ProductEditorPage (Phase 9B.2)", () => {
  it("shows honest fail-closed entitlement banner when POST /merchant/products returns 403", async () => {
    const apiClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => makeWorkspaces()),
      request: vi.fn(async (path: string, opts: { method: string }) => {
        if (path === "/merchant/products" && opts.method === "POST") {
          throw new MerchantApiError({
            kind: "FORBIDDEN",
            status: 403,
            code: "FORBIDDEN",
            title: "Access denied",
            detail: "Entitlement verification failed: quota limit cannot be verified",
          });
        }
        return { items: [], hasMore: false };
      }) as never,
    });

    const { unmount } = renderAtPath(apiClient, "/products/new");
    await screen.findByRole("heading", { level: 1, name: "New product" }, { timeout: 5000 });
    fireEvent.change(screen.getByLabelText(/Product title/i), {
      target: { value: "Ceramic Pour-Over Dripper" },
    });
    expect(screen.getByLabelText(/URL slug/i)).toHaveValue("ceramic-pour-over-dripper");
    fireEvent.click(screen.getByRole("button", { name: "Create draft product" }));

    await screen.findByText("Product creation restricted by plan or workspace policy");
    expect(screen.getAllByText(/max_products/i).length).toBeGreaterThanOrEqual(1);
    unmount();
  }, 15000);

  it("locks slug on published products, warns on dirty tab switch, and saves with If-Match", async () => {
    const calls: { path: string; method: string; ifMatch?: number | string }[] = [];
    const apiClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => makeWorkspaces()),
      request: vi.fn(
        async (path: string, opts: { method: string; ifMatchVersion?: number | string }) => {
          calls.push({ path, method: opts.method, ifMatch: opts.ifMatchVersion });
          if (path === "/merchant/products/prod-pub" && opts.method === "GET") {
            return PUBLISHED_PRODUCT;
          }
          if (path === "/merchant/products/prod-pub" && opts.method === "PATCH") {
            return { ...PUBLISHED_PRODUCT, title: "Home Jersey 2026", version: 5 };
          }
          return { items: [], hasMore: false };
        },
      ) as never,
    });

    const { unmount } = renderAtPath(apiClient, "/products/prod-pub");
    await screen.findByRole("heading", { level: 1, name: "Home Jersey" });
    expect(screen.getByLabelText(/URL slug/i)).toBeDisabled();

    fireEvent.change(screen.getByLabelText(/Product title/i), {
      target: { value: "Home Jersey 2026" },
    });

    // Dirty tab switch triggers confirmation dialog
    fireEvent.click(screen.getByRole("tab", { name: "Categories & Attributes" }));
    const confirm = await screen.findByRole("dialog");
    expect(within(confirm).getByText("Discard unsaved details?")).toBeInTheDocument();
    fireEvent.click(within(confirm).getByRole("button", { name: "Cancel" }));

    fireEvent.click(screen.getByRole("button", { name: "Save details" }));
    await screen.findByText("Product details saved");
    expect(calls.find((c) => c.method === "PATCH")).toEqual({
      path: "/merchant/products/prod-pub",
      method: "PATCH",
      ifMatch: 4,
    });
    unmount();
  });

  it("assigns categories and non-variant-axis attributes and reports variant matrix partial outcomes", async () => {
    const requests: { path: string; method: string; ifMatch?: number | string; body?: unknown }[] =
      [];
    const apiClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => makeWorkspaces()),
      request: vi.fn(
        async (
          path: string,
          opts: { method: string; ifMatchVersion?: number | string; body?: unknown },
        ) => {
          requests.push({
            path,
            method: opts.method,
            ifMatch: opts.ifMatchVersion,
            body: opts.body,
          });
          if (path === "/merchant/products/prod-draft" && opts.method === "GET") {
            return DRAFT_PRODUCT;
          }
          if (path.startsWith("/merchant/categories")) {
            return { items: [CATEGORY_APPAREL], hasMore: false };
          }
          if (path.startsWith("/merchant/attributes")) {
            return {
              items: path.includes("variantAxis=true")
                ? [SIZE_ATTR, COLOR_ATTR]
                : [SIZE_ATTR, COLOR_ATTR, MATERIAL_ATTR],
              hasMore: false,
            };
          }
          if (path === "/merchant/products/prod-draft/categories" && opts.method === "GET") {
            return { productId: "prod-draft", items: [], productVersion: 2 };
          }
          if (path === "/merchant/products/prod-draft/categories" && opts.method === "PUT") {
            return { productId: "prod-draft", items: [CATEGORY_APPAREL], productVersion: 3 };
          }
          if (path === "/merchant/products/prod-draft/attributes" && opts.method === "GET") {
            return { productId: "prod-draft", items: [], productVersion: 3 };
          }
          if (path === "/merchant/products/prod-draft/attributes" && opts.method === "PUT") {
            return { productId: "prod-draft", items: [], productVersion: 4 };
          }
          if (path === "/merchant/products/prod-draft/variants" && opts.method === "GET") {
            return { items: [EXISTING_VARIANT] };
          }
          if (path === "/merchant/products/prod-draft/variants" && opts.method === "POST") {
            return {
              ...EXISTING_VARIANT,
              id: "var-2",
              sku: "AWAY-L-BLK",
              version: 1,
            };
          }
          return { items: [], hasMore: false };
        },
      ) as never,
    });

    const { unmount } = renderAtPath(apiClient, "/products/prod-draft");
    await screen.findByRole("heading", { level: 1, name: "Away Matchday Jersey" });

    // Taxonomy tab: assign category + descriptive attribute (variant axis Size must NOT appear here)
    fireEvent.click(screen.getByRole("tab", { name: "Categories & Attributes" }));
    await screen.findByText("Match Kits");
    expect(screen.queryByRole("heading", { name: "Size" })).not.toBeInTheDocument();
    fireEvent.click(screen.getByLabelText(/Match Kits/i));
    fireEvent.click(screen.getByRole("button", { name: "Save categories" }));
    await screen.findByText("Categories saved");

    fireEvent.click(screen.getByLabelText("Cotton"));
    fireEvent.click(screen.getByRole("button", { name: "Save attributes" }));
    await screen.findByText("Attributes saved");

    // Variants tab: matrix skips existing AWAY-M-BLK and creates AWAY-L-BLK
    fireEvent.click(screen.getByRole("tab", { name: "Variants & SKUs" }));
    await screen.findByText("AWAY-M-BLK");
    fireEvent.click(screen.getByRole("button", { name: "Generate matrix" }));
    const matrixDialog = await screen.findByRole("dialog");
    fireEvent.change(within(matrixDialog).getByLabelText(/SKU prefix/i), {
      target: { value: "AWAY" },
    });
    fireEvent.click(within(matrixDialog).getByLabelText("Medium"));
    fireEvent.click(within(matrixDialog).getByLabelText("Large"));
    fireEvent.click(within(matrixDialog).getByLabelText("Black"));

    await waitFor(() => {
      expect(within(matrixDialog).getByText("Exists")).toBeInTheDocument();
      expect(within(matrixDialog).getByText("New")).toBeInTheDocument();
    });
    fireEvent.click(
      within(matrixDialog).getByRole("button", { name: "Create missing combinations" }),
    );
    await within(matrixDialog).findByText(/Created: 1 · Skipped existing: 1 · Failed: 0/i);

    const catPut = requests.find((r) => r.method === "PUT" && r.path.endsWith("/categories"));
    expect(catPut?.ifMatch).toBe(2);
    unmount();
  });

  it("blocks CATALOG_READ-only roles from /products/new and disables variant edits", async () => {
    const apiClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => makeWorkspaces(true)),
      request: vi.fn(async (path: string) => {
        if (path === "/merchant/products/prod-draft") return DRAFT_PRODUCT;
        if (path.endsWith("/variants")) return { items: [EXISTING_VARIANT] };
        return { items: [], hasMore: false };
      }) as never,
    });

    const { unmount } = renderAtPath(apiClient, "/products/new");
    await screen.findByText("Permission required");
    unmount();

    const { unmount: unmountEdit } = renderAtPath(apiClient, "/products/prod-draft");
    await screen.findByRole("heading", { level: 1, name: "Away Matchday Jersey" });
    expect(screen.queryByRole("button", { name: "Save details" })).not.toBeInTheDocument();
    fireEvent.click(screen.getByRole("tab", { name: "Variants & SKUs" }));
    await screen.findByText("AWAY-M-BLK");
    expect(screen.queryByRole("button", { name: "Add variant" })).not.toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Generate matrix" })).not.toBeInTheDocument();
    unmountEdit();
  });
});
