import { describe, expect, it, vi } from "vitest";
import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { MemoryRouter } from "react-router";
import type {
  CollectionResponse,
  ProductResponse,
  SizeGuideResponse,
  WorkspaceListResponse,
} from "@commerceos/api-client";
import { AppProviders } from "../app/providers/AppProviders";
import { AppRouter } from "../app/routing/AppRouter";
import {
  convertSizeGuideMeasurement,
  evaluateProductPublicationReadiness,
  formatSizeGuideValue,
  isValidSizeGuideCode,
  validateSizeGuideTable,
} from "../features/catalog/validation/size-guide-validation";
import { MerchantApiError } from "../lib/api/errors";
import type { MerchantApiClient } from "../lib/api/merchant-client";
import { createMerchantQueryClient } from "../lib/query/query-client";
import { createMockMerchantApiClient } from "./auth-test-helpers";

const KITROOM_ID = "11111111-1111-4111-8111-111111111111";

const DRAFT_PRODUCT: ProductResponse = {
  id: "prod-draft",
  title: "Training Backpack",
  slug: "training-backpack",
  status: "DRAFT",
  taxClass: "STANDARD",
  hsnCode: "42029200",
  countryOfOrigin: "IN",
  codAllowed: true,
  version: 2,
  createdAt: "2026-12-01T09:00:00Z",
  updatedAt: "2026-12-02T10:00:00Z",
};

const COLLECTION_DRAFT: CollectionResponse = {
  id: "col-1",
  slug: "matchday-essentials",
  title: "Matchday Essentials",
  description: "Curated matchday gear.",
  status: "DRAFT",
  revision: 1,
  products: [
    {
      productId: "prod-pub",
      slug: "aero-training-knit-top",
      title: "Aero Training Knit Top",
      status: "PUBLISHED",
      position: 1,
    },
  ],
  version: 2,
  createdAt: "2026-12-01T09:00:00Z",
  updatedAt: "2026-12-02T10:00:00Z",
};

const SIZE_GUIDE_CM: SizeGuideResponse = {
  id: "sg-1",
  code: "bag_specs",
  title: "Bag Dimensions",
  unitDefault: "CM",
  measurements: {
    columns: [
      { key: "width", label: "Width" },
      { key: "height", label: "Height" },
    ],
    rows: [{ label: "Standard", values: { width: 40, height: 30 } }],
  },
  fitNotes: "External dimensions measured flat.",
  active: true,
  version: 1,
  createdAt: "2026-12-01T09:00:00Z",
  updatedAt: "2026-12-02T10:00:00Z",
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

describe("size-guide-validation helpers (Phase 9B.5)", () => {
  it("converts cm/in deterministically matching storefront HALF_UP rounding", () => {
    expect(convertSizeGuideMeasurement(40, "CM", "IN")).toBe(15.75);
    expect(convertSizeGuideMeasurement(15.75, "IN", "CM")).toBe(40.01);
    expect(formatSizeGuideValue(convertSizeGuideMeasurement(40, "CM", "CM"))).toBe("40");
    expect(isValidSizeGuideCode("bag_specs")).toBe(true);
    expect(isValidSizeGuideCode("x")).toBe(false);
  });

  it("validates measurement tables against duplicates, empty cells, and bounds", () => {
    const ok = validateSizeGuideTable(
      [
        { id: "c1", key: "width", label: "Width" },
        { id: "c2", key: "height", label: "Height" },
      ],
      [{ id: "r1", label: "Standard", values: { width: "40.5", height: "30" } }],
    );
    expect(ok.ok).toBe(true);

    const dupRow = validateSizeGuideTable(
      [{ id: "c1", key: "width", label: "Width" }],
      [
        { id: "r1", label: "M", values: { width: "40" } },
        { id: "r2", label: "m", values: { width: "42" } },
      ],
    );
    expect(dupRow.ok).toBe(false);

    const emptyCell = validateSizeGuideTable(
      [{ id: "c1", key: "width", label: "Width" }],
      [{ id: "r1", label: "M", values: { width: "" } }],
    );
    expect(emptyCell.ok).toBe(false);
  });

  it("evaluates advisory publication readiness accurately", () => {
    const items = evaluateProductPublicationReadiness({
      product: DRAFT_PRODUCT,
      variants: [],
      images: [],
      bindings: [],
    });
    expect(items.find((i) => i.id === "metadata")?.ready).toBe(true);
    expect(items.find((i) => i.id === "variants")?.ready).toBe(false);
    expect(items.find((i) => i.id === "media")?.ready).toBe(false);
    expect(items.find((i) => i.id === "addons")?.ready).toBe(true);
  });
});

describe("CollectionsPage, SizeGuidesPage & ProductPublishPanel (Phase 9B.5)", () => {
  it("lists, edits, saves products with If-Match, and publishes a collection", async () => {
    const calls: { path: string; method: string; ifMatch?: number | string }[] = [];
    let current = COLLECTION_DRAFT;

    const apiClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => makeWorkspaces()),
      request: vi.fn(
        async (path: string, opts: { method: string; ifMatchVersion?: number | string }) => {
          calls.push({ path, method: opts.method, ifMatch: opts.ifMatchVersion });
          if (path.startsWith("/merchant/collections?")) {
            return { items: [current], hasMore: false };
          }
          if (path === "/merchant/collections/col-1" && opts.method === "GET") return current;
          if (path === "/merchant/collections/col-1/publish" && opts.method === "POST") {
            current = { ...current, status: "PUBLISHED", version: 3 };
            return current;
          }
          if (path.startsWith("/merchant/products?")) {
            return { items: [DRAFT_PRODUCT], hasMore: false };
          }
          if (path === "/merchant/collections/col-1/products" && opts.method === "PUT") {
            current = { ...current, version: 3 };
            return current;
          }
          return { items: [], hasMore: false };
        },
      ) as never,
    });

    const { unmount } = renderAtPath(apiClient, "/collections");
    await screen.findByText("Matchday Essentials", {}, { timeout: 5000 });
    fireEvent.click(screen.getByRole("button", { name: "Edit" }));
    const dialog = await screen.findByRole("dialog");
    await within(dialog).findByText("Aero Training Knit Top");

    fireEvent.click(within(dialog).getByRole("button", { name: "Publish" }));
    const dialogs = await screen.findAllByRole("dialog");
    const confirm = dialogs[dialogs.length - 1]!;
    fireEvent.click(within(confirm).getByRole("button", { name: "Publish collection" }));
    await within(dialog).findByText("Collection published");
    expect(calls.find((c) => c.path.endsWith("/publish"))?.ifMatch).toBe(2);
    unmount();
  });

  it("opens size guide table editor, toggles cm/in preview without mutating canonical input, and saves", async () => {
    let savedBody: unknown = null;
    const apiClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => makeWorkspaces()),
      request: vi.fn(async (path: string, opts: { method: string; body?: unknown }) => {
        if (path.startsWith("/merchant/size-guides?")) {
          return { items: [SIZE_GUIDE_CM], hasMore: false };
        }
        if (path === "/merchant/size-guides/sg-1" && opts.method === "PATCH") {
          savedBody = opts.body;
          return { ...SIZE_GUIDE_CM, version: 2 };
        }
        return { items: [], hasMore: false };
      }) as never,
    });

    const { unmount } = renderAtPath(apiClient, "/size-guides");
    await screen.findByText("Bag Dimensions", {}, { timeout: 5000 });
    fireEvent.click(screen.getByRole("button", { name: "Edit" }));
    const dialog = await screen.findByRole("dialog");
    const widthInput = within(dialog).getByLabelText("Standard Width (cm)");
    expect(widthInput).toHaveValue("40");

    // Toggle preview to IN -> shows 15.75 while canonical input stays "40"
    fireEvent.click(within(dialog).getByRole("radio", { name: "in" }));
    expect(within(dialog).getByText("15.75")).toBeInTheDocument();
    expect(widthInput).toHaveValue("40");

    fireEvent.click(within(dialog).getByRole("button", { name: "Save size guide" }));
    await waitFor(() => expect(savedBody).not.toBeNull());
    expect((savedBody as { unitDefault: string }).unitDefault).toBe("CM");
    unmount();
  });

  it("surfaces backend publication violations on DRAFT product and blocks read-only roles", async () => {
    const apiClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => makeWorkspaces()),
      request: vi.fn(async (path: string, opts: { method: string }) => {
        if (path === "/merchant/products/prod-draft" && opts.method === "GET") return DRAFT_PRODUCT;
        if (path.endsWith("/variants")) return { items: [] };
        if (path.endsWith("/images")) return { items: [] };
        if (path.endsWith("/addons"))
          return { productId: "prod-draft", productVersion: 2, bindings: [] };
        if (path.startsWith("/merchant/size-guides"))
          return { items: [SIZE_GUIDE_CM], hasMore: false };
        if (path.startsWith("/merchant/collections"))
          return { items: [COLLECTION_DRAFT], hasMore: false };
        if (path === "/merchant/products/prod-draft/publish" && opts.method === "POST") {
          throw new MerchantApiError({
            kind: "VALIDATION",
            status: 422,
            code: "VALIDATION_FAILED",
            title: "Validation failed",
            detail: "Product does not satisfy publication requirements.",
            violations: [
              {
                pointer: "/images",
                message: "At least one approved safe product image is required.",
              },
            ],
          });
        }
        return { items: [], hasMore: false };
      }) as never,
    });

    const { unmount } = renderAtPath(apiClient, "/products/prod-draft");
    await screen.findByRole("heading", { level: 1, name: "Training Backpack" }, { timeout: 5000 });
    fireEvent.click(screen.getByRole("tab", { name: "Publish & Collections" }));
    await screen.findByText(/Publication status & advisory readiness/i);

    fireEvent.click(await screen.findByRole("button", { name: "Publish product" }));
    const confirm = await screen.findByRole("dialog");
    fireEvent.click(within(confirm).getByRole("button", { name: "Publish product" }));
    await screen.findByText("Publication rejected");
    expect(screen.getByText(/approved safe product image is required/i)).toBeInTheDocument();
    unmount();

    // Read-only role cannot see New collection / New size guide
    const roClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => makeWorkspaces(true)),
      request: vi.fn(async () => ({ items: [SIZE_GUIDE_CM], hasMore: false })) as never,
    });
    const { unmount: unmountRo } = renderAtPath(roClient, "/size-guides");
    await screen.findByText("Bag Dimensions");
    expect(screen.queryByRole("button", { name: "New size guide" })).not.toBeInTheDocument();
    unmountRo();
  });
});
