import { describe, expect, it, vi } from "vitest";
import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { MemoryRouter } from "react-router";
import type {
  ProductPageResponse,
  ProductResponse,
  ProductSummaryResponse,
  WorkspaceListResponse,
} from "@commerceos/api-client";
import { AppProviders } from "../app/providers/AppProviders";
import { AppRouter } from "../app/routing/AppRouter";
import { formatPaiseToInput, parseInrToPaise } from "../features/catalog/validation/catalog-money";
import { MerchantApiError } from "../lib/api/errors";
import { createMerchantApiClient, type MerchantApiClient } from "../lib/api/merchant-client";
import { createMerchantQueryClient } from "../lib/query/query-client";
import { AUTHENTICATED_SESSION_FIXTURE, createMockMerchantApiClient } from "./auth-test-helpers";

const KITROOM_ID = "11111111-1111-4111-8111-111111111111";
const LOOMCRAFT_ID = "22222222-2222-4222-8222-222222222222";

const KITROOM_PRODUCTS: readonly ProductSummaryResponse[] = [
  {
    id: "p-1",
    title: "Home Matchday Jersey",
    slug: "home-matchday-jersey",
    status: "PUBLISHED",
    taxClass: "STANDARD",
    hsnCode: "61091000",
    countryOfOrigin: "IN",
    codAllowed: true,
    sizeGuideId: "sg-1",
    hasSizeGuideOverride: false,
    publishedAt: "2026-12-01T10:00:00Z",
    version: 3,
    createdAt: "2026-12-01T09:00:00Z",
    updatedAt: "2026-12-02T10:00:00Z",
  },
  {
    id: "p-2",
    title: "Training Draft Tee",
    slug: "training-draft-tee",
    status: "DRAFT",
    taxClass: "STANDARD",
    hsnCode: "61099000",
    countryOfOrigin: "IN",
    codAllowed: false,
    sizeGuideId: undefined,
    hasSizeGuideOverride: false,
    version: 1,
    createdAt: "2026-12-03T09:00:00Z",
    updatedAt: "2026-12-03T09:00:00Z",
  },
];

const LOOMCRAFT_PRODUCTS: readonly ProductSummaryResponse[] = [
  {
    id: "l-1",
    title: "Handloom Cotton Kurta",
    slug: "handloom-cotton-kurta",
    status: "PUBLISHED",
    taxClass: "REDUCED",
    hsnCode: "62052000",
    countryOfOrigin: "IN",
    codAllowed: true,
    hasSizeGuideOverride: false,
    publishedAt: "2026-12-01T10:00:00Z",
    version: 2,
    createdAt: "2026-12-01T09:00:00Z",
    updatedAt: "2026-12-02T10:00:00Z",
  },
];

function renderAtProducts(apiClient: MerchantApiClient, initialPath = "/products") {
  return render(
    <MemoryRouter initialEntries={[initialPath]}>
      <AppProviders apiClient={apiClient} queryClient={createMerchantQueryClient()}>
        <AppRouter />
      </AppProviders>
    </MemoryRouter>,
  );
}

function buildProductDetail(summary: ProductSummaryResponse): ProductResponse {
  return {
    id: summary.id,
    title: summary.title,
    slug: summary.slug,
    description: `Detailed copy for ${summary.title}`,
    status: summary.status,
    taxClass: summary.taxClass,
    hsnCode: summary.hsnCode,
    countryOfOrigin: summary.countryOfOrigin,
    codAllowed: summary.codAllowed,
    sizeGuideId: summary.sizeGuideId,
    publishedAt: summary.publishedAt,
    version: summary.version,
    createdAt: summary.createdAt,
    updatedAt: summary.updatedAt,
  };
}

function makeWorkspaces(options?: {
  readonly readOnly?: boolean;
  readonly multiTenant?: boolean;
}): WorkspaceListResponse {
  const perms = options?.readOnly
    ? (["CATALOG_READ"] as const)
    : (["CATALOG_READ", "CATALOG_WRITE"] as const);
  const workspaces = [
    {
      tenantId: KITROOM_ID,
      name: "Kitroom",
      slug: "kitroom",
      systemRole: options?.readOnly ? ("FULFILMENT" as const) : ("CATALOG" as const),
      effectivePermissions: [...perms],
      extraPermissions: [],
      mfaMandatory: true,
    },
  ];
  if (options?.multiTenant) {
    workspaces.push({
      tenantId: LOOMCRAFT_ID,
      name: "Loomcraft Goods",
      slug: "loomcraft-goods",
      systemRole: options?.readOnly ? ("FULFILMENT" as const) : ("CATALOG" as const),
      effectivePermissions: [...perms],
      extraPermissions: [],
      mfaMandatory: true,
    });
  }
  return { workspaces };
}

describe("parseInrToPaise & formatPaiseToInput", () => {
  it("converts valid INR rupee strings into exact integer paise without float drift", () => {
    expect(parseInrToPaise("499")).toEqual({ ok: true, paise: 49900 });
    expect(parseInrToPaise("1499.50")).toEqual({ ok: true, paise: 149950 });
    expect(parseInrToPaise("19.99")).toEqual({ ok: true, paise: 1999 });
    expect(parseInrToPaise("0.10")).toEqual({ ok: true, paise: 10 });
    expect(parseInrToPaise("0")).toEqual({ ok: true, paise: 0 });
    expect(parseInrToPaise("12.5")).toEqual({ ok: true, paise: 1250 });
    expect(formatPaiseToInput(149950)).toBe("1499.50");
    expect(formatPaiseToInput(10)).toBe("0.10");
  });

  it("rejects negative, malformed, excess-decimal, and zero-when-disallowed inputs", () => {
    expect(parseInrToPaise("-10").ok).toBe(false);
    expect(parseInrToPaise("10.123").ok).toBe(false);
    expect(parseInrToPaise("1,000").ok).toBe(false);
    expect(parseInrToPaise("1e3").ok).toBe(false);
    expect(parseInrToPaise("₹499").ok).toBe(false);
    expect(parseInrToPaise("0", { allowZero: false }).ok).toBe(false);
    expect(parseInrToPaise("   ").ok).toBe(false);
  });
});

describe("ProductsListPage (Phase 9B.1)", () => {
  it("lists tenant products, supports status filtering, honest loaded-page filtering, and detail inspection", async () => {
    const request = vi.fn(async (path: string, opts: { method: string; signal?: AbortSignal }) => {
      if (path.startsWith("/merchant/products/p-1")) {
        return buildProductDetail(KITROOM_PRODUCTS[0]!);
      }
      if (path.includes("status=DRAFT")) {
        return { items: [KITROOM_PRODUCTS[1]!], hasMore: false } satisfies ProductPageResponse;
      }
      expect(opts.method).toBe("GET");
      return { items: [...KITROOM_PRODUCTS], hasMore: false } satisfies ProductPageResponse;
    });

    const apiClient = createMockMerchantApiClient({
      getSession: vi.fn(async () => AUTHENTICATED_SESSION_FIXTURE),
      listAuthorizedWorkspaces: vi.fn(async () => makeWorkspaces()),
      request: request as never,
    });

    const { unmount } = renderAtProducts(apiClient);

    await screen.findByText("Home Matchday Jersey", {}, { timeout: 5000 });
    expect(screen.getByText("Training Draft Tee")).toBeInTheDocument();
    expect(screen.getByPlaceholderText(/Filter loaded page/i)).toBeInTheDocument();

    // Loaded-page text filter narrows visible rows locally
    fireEvent.change(screen.getByLabelText(/Filter loaded page by title, slug, or HSN/i), {
      target: { value: "61091000" },
    });
    expect(screen.getByText("Home Matchday Jersey")).toBeInTheDocument();
    expect(screen.queryByText("Training Draft Tee")).not.toBeInTheDocument();
    fireEvent.change(screen.getByLabelText(/Filter loaded page by title, slug, or HSN/i), {
      target: { value: "" },
    });

    // Status filter queries backend with status=DRAFT
    fireEvent.change(screen.getByLabelText("Filter by status"), {
      target: { value: "DRAFT" },
    });
    await waitFor(() => {
      expect(request).toHaveBeenCalledWith(
        expect.stringContaining("/merchant/products?status=DRAFT"),
        expect.objectContaining({ method: "GET", includeTenantHeader: true }),
      );
    });
    await screen.findByText("Training Draft Tee");
    expect(screen.queryByText("Home Matchday Jersey")).not.toBeInTheDocument();

    // Switch back to all and inspect product detail drawer
    fireEvent.change(screen.getByLabelText("Filter by status"), { target: { value: "" } });
    await screen.findByText("Home Matchday Jersey", {}, { timeout: 5000 });
    fireEvent.click(screen.getAllByRole("button", { name: "Inspect" })[0]!);
    const dialog = await screen.findByRole("dialog");
    expect(
      await within(dialog).findByText("Detailed copy for Home Matchday Jersey"),
    ).toBeInTheDocument();
    expect(within(dialog).getByText("Version 3")).toBeInTheDocument();

    unmount();
  });

  it("handles keyset pagination and recovers from an expired or invalid cursor error", async () => {
    let pageCalls = 0;
    const request = vi.fn(async (path: string) => {
      pageCalls += 1;
      if (path.includes("cursor=cur-bad")) {
        throw new MerchantApiError({
          kind: "VALIDATION",
          status: 400,
          code: "INVALID_CURSOR",
          title: "Invalid cursor",
          detail: "Cursor is invalid or expired.",
        });
      }
      if (path.includes("cursor=cur-page-2")) {
        return {
          items: [KITROOM_PRODUCTS[1]!],
          nextCursor: "cur-bad",
          hasMore: true,
        } satisfies ProductPageResponse;
      }
      return {
        items: [KITROOM_PRODUCTS[0]!],
        nextCursor: "cur-page-2",
        hasMore: true,
      } satisfies ProductPageResponse;
    });

    const apiClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => makeWorkspaces()),
      request: request as never,
    });

    const { unmount } = renderAtProducts(apiClient);

    await screen.findByText("Home Matchday Jersey", {}, { timeout: 5000 });
    fireEvent.click(screen.getByRole("button", { name: "Next" }));
    await screen.findByText("Training Draft Tee");
    expect(screen.getByText(/Page 2/)).toBeInTheDocument();

    // Advance into invalid cursor error -> reset to first page (served immediately from cache)
    fireEvent.click(screen.getByRole("button", { name: "Next" }));
    await screen.findByText("Pagination cursor expired or invalid");
    fireEvent.click(screen.getByRole("button", { name: "Reset to first page" }));
    await screen.findByText("Home Matchday Jersey", {}, { timeout: 5000 });
    expect(screen.queryByText("Pagination cursor expired or invalid")).not.toBeInTheDocument();
    expect(pageCalls).toBe(3);

    unmount();
  });

  it("hides Archive controls for CATALOG_READ-only roles and sends If-Match when authorized", async () => {
    const roApi = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => makeWorkspaces({ readOnly: true })),
      request: vi.fn(async () => ({ items: [...KITROOM_PRODUCTS], hasMore: false })) as never,
    });
    const { unmount: unmountRo } = renderAtProducts(roApi);
    await screen.findByText("Home Matchday Jersey", {}, { timeout: 5000 });
    expect(screen.queryByRole("button", { name: "Archive" })).not.toBeInTheDocument();
    unmountRo();

    // Now CATALOG_WRITE user confirms archive and triggers If-Match header
    const requests: { path: string; method: string; ifMatch?: number | string }[] = [];
    let archived = false;
    const rwApi = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => makeWorkspaces({ readOnly: false })),
      request: vi.fn(
        async (path: string, opts: { method: string; ifMatchVersion?: number | string }) => {
          requests.push({ path, method: opts.method, ifMatch: opts.ifMatchVersion });
          if (opts.method === "POST" && path.endsWith("/archive")) {
            archived = true;
            return {
              ...buildProductDetail(KITROOM_PRODUCTS[0]!),
              status: "ARCHIVED",
              version: 4,
            };
          }
          return {
            items: [
              archived
                ? { ...KITROOM_PRODUCTS[0]!, status: "ARCHIVED", version: 4 }
                : KITROOM_PRODUCTS[0]!,
            ],
            hasMore: false,
          };
        },
      ) as never,
    });

    const { unmount: unmountRw } = renderAtProducts(rwApi);
    await screen.findByText("Home Matchday Jersey", {}, { timeout: 5000 });
    fireEvent.click(screen.getByRole("button", { name: "Archive" }));
    const confirmDialog = await screen.findByRole("dialog");
    fireEvent.click(within(confirmDialog).getByRole("button", { name: "Archive product" }));

    await screen.findByText("Product archived");
    const archiveCall = requests.find((r) => r.method === "POST" && r.path.endsWith("/archive"));
    expect(archiveCall).toEqual({
      path: "/merchant/products/p-1/archive",
      method: "POST",
      ifMatch: 3,
    });
    unmountRw();
  });

  it("shows reload recovery alert on 412 PRECONDITION_FAILED and forwards X-Tenant-Id via real client", async () => {
    const capturedHeaders: Record<string, string>[] = [];
    let activeTenant: string | null = null;
    const fetchImpl = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      const headers = new Headers(init?.headers);
      const headerObj: Record<string, string> = {};
      headers.forEach((v, k) => {
        headerObj[k] = v;
      });
      capturedHeaders.push(headerObj);

      if (url.endsWith("/auth/session")) {
        return new Response(JSON.stringify(AUTHENTICATED_SESSION_FIXTURE), {
          status: 200,
          headers: { "content-type": "application/json" },
        });
      }
      if (url.endsWith("/auth/workspaces")) {
        return new Response(JSON.stringify(makeWorkspaces({ multiTenant: true })), {
          status: 200,
          headers: { "content-type": "application/json" },
        });
      }
      if (url.includes("/archive")) {
        return new Response(
          JSON.stringify({
            title: "Precondition failed",
            detail: "Product ETag version mismatch; reload and retry.",
            code: "PRECONDITION_FAILED",
            status: 412,
          }),
          { status: 412, headers: { "content-type": "application/problem+json" } },
        );
      }
      if (url.includes("/merchant/products")) {
        const tenant = headers.get("x-tenant-id");
        const items = tenant === LOOMCRAFT_ID ? LOOMCRAFT_PRODUCTS : KITROOM_PRODUCTS;
        return new Response(JSON.stringify({ items, hasMore: false }), {
          status: 200,
          headers: { "content-type": "application/json" },
        });
      }
      return new Response(JSON.stringify({}), {
        status: 404,
        headers: { "content-type": "application/json" },
      });
    });

    const apiClient = createMerchantApiClient({
      baseUrl: "/api/v1",
      fetchImpl: fetchImpl as unknown as typeof fetch,
      getActiveTenantId: () => activeTenant,
    });

    // Render with activeTenant bound cleanly via a tiny wrapper matching AppProviders runtime behavior
    const { unmount } = render(
      <MemoryRouter initialEntries={["/products"]}>
        <AppProviders
          apiClient={{
            ...apiClient,
            request: (path, opts) => apiClient.request(path, opts),
          }}
          queryClient={createMerchantQueryClient()}
        >
          <AppRouter />
        </AppProviders>
      </MemoryRouter>,
    );

    // Wait for explicit multi-tenant workspace selection (let WorkspaceProvider bind tenant on click via its runtime store)
    await screen.findByRole("heading", { level: 1, name: /select a workspace/i });
    activeTenant = KITROOM_ID;
    fireEvent.click(screen.getByRole("button", { name: /Kitroom/i }));
    await screen.findByText("Home Matchday Jersey", {}, { timeout: 5000 });

    const listHeader = capturedHeaders.find((h) => h["x-tenant-id"] === KITROOM_ID);
    expect(listHeader).toBeDefined();

    // Trigger 412 stale-version archive conflict
    fireEvent.click(screen.getAllByRole("button", { name: "Archive" })[0]!);
    const confirmDialog = await screen.findByRole("dialog");
    fireEvent.click(within(confirmDialog).getByRole("button", { name: "Archive product" }));
    await screen.findByText("Product was updated elsewhere");
    expect(screen.getByRole("button", { name: "Reload catalog" })).toBeInTheDocument();

    unmount();
  });
});
