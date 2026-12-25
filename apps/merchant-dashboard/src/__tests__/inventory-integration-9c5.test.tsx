import { afterEach, describe, expect, it, vi } from "vitest";
import { cleanup, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { MemoryRouter } from "react-router";
import type {
  InventoryItemResponse,
  InventoryPageResponse,
  MerchantWorkspaceSummary,
  ProductResponse,
  StockMovementPageResponse,
  VariantResponse,
} from "@commerceos/api-client";
import { AppProviders } from "../app/providers/AppProviders";
import { AppRouter } from "../app/routing/AppRouter";
import { ProductVariantsSection } from "../features/catalog/components/ProductVariantsSection";
import { resolveSafeWorkspaceRoute } from "../features/workspace/workspace-routing";
import { MerchantApiError } from "../lib/api/errors";
import { createMerchantQueryClient } from "../lib/query/query-client";
import { AUTHENTICATED_SESSION_FIXTURE, createMockMerchantApiClient } from "./auth-test-helpers";

const KITROOM_ID = "11111111-1111-4111-8111-111111111111";
const LOOMCRAFT_ID = "22222222-2222-4222-8222-222222222222";
const ARCHIVED_PRODUCT_ID = "prod-arch-1";
const ARCHIVED_PRODUCT_SLUG = "legacy-knit-polo";
const VARIANT_ALPHA_ID = "var-kr-alpha";
const KITROOM_INV_ID = "inv-kr-1";

const MANAGER_WS: MerchantWorkspaceSummary = {
  tenantId: KITROOM_ID,
  name: "Kitroom",
  slug: "kitroom",
  systemRole: "MANAGER",
  effectivePermissions: [
    "CATALOG_READ",
    "CATALOG_WRITE",
    "INVENTORY_MANAGE",
    "INVENTORY_FULFILMENT_ADJUST",
    "ORDER_VIEW",
  ],
  extraPermissions: [],
  mfaMandatory: true,
};

const LOOMCRAFT_MANAGER_WS: MerchantWorkspaceSummary = {
  ...MANAGER_WS,
  tenantId: LOOMCRAFT_ID,
  name: "Loomcraft Goods",
  slug: "loomcraft",
};

const FULFILMENT_WS: MerchantWorkspaceSummary = {
  tenantId: KITROOM_ID,
  name: "Kitroom",
  slug: "kitroom",
  systemRole: "FULFILMENT",
  effectivePermissions: [
    "CATALOG_READ",
    "INVENTORY_FULFILMENT_ADJUST",
    "ORDER_FULFILMENT_VIEW",
    "ORDER_FULFIL_SHIP",
  ],
  extraPermissions: [],
  mfaMandatory: false,
};

const CATALOG_WS: MerchantWorkspaceSummary = {
  tenantId: KITROOM_ID,
  name: "Kitroom",
  slug: "kitroom",
  systemRole: "CATALOG",
  effectivePermissions: ["CATALOG_READ", "CATALOG_WRITE"],
  extraPermissions: [],
  mfaMandatory: false,
};

const FINANCE_EXTRA_GRANT_WS: MerchantWorkspaceSummary = {
  tenantId: KITROOM_ID,
  name: "Kitroom",
  slug: "kitroom",
  systemRole: "FINANCE",
  effectivePermissions: [
    "CATALOG_READ",
    "ORDER_VIEW",
    "ORDER_FULFILMENT_VIEW",
    "REFUND_INITIATE",
    "FINANCE_EXPORT",
    "AUDIT_VIEW_SCOPED",
    "THEME_PUBLISH",
  ],
  extraPermissions: ["REFUND_INITIATE", "FINANCE_EXPORT", "THEME_PUBLISH"],
  mfaMandatory: true,
};

const ARCHIVED_PRODUCT: ProductResponse = {
  id: ARCHIVED_PRODUCT_ID,
  title: "Legacy Knit Polo",
  slug: ARCHIVED_PRODUCT_SLUG,
  description: "Archived heritage jersey.",
  status: "ARCHIVED",
  taxClass: "STANDARD",
  hsnCode: "61091000",
  countryOfOrigin: "IN",
  codAllowed: true,
  version: 5,
  createdAt: "2026-12-01T09:00:00Z",
  updatedAt: "2026-12-02T10:00:00Z",
};

const VARIANT_ALPHA: VariantResponse = {
  id: VARIANT_ALPHA_ID,
  productId: ARCHIVED_PRODUCT_ID,
  sku: "SHARED-TSHIRT",
  optionSignature: "size=L",
  options: [
    {
      attributeId: "attr-size",
      attributeCode: "size",
      attributeLabel: "Size",
      attributeValueId: "val-l",
      valueCode: "l",
      valueLabel: "Large",
    },
  ],
  pricePaise: 149900,
  weightG: 260,
  active: false,
  version: 3,
};

const KITROOM_ITEM: InventoryItemResponse = {
  id: KITROOM_INV_ID,
  locationId: "loc-kr-origin",
  locationCode: "BLR-MAIN",
  locationName: "Bengaluru Hub",
  productId: ARCHIVED_PRODUCT_ID,
  productTitle: "Kitroom Shared Tee",
  variantId: VARIANT_ALPHA_ID,
  sku: "SHARED-TSHIRT",
  onHand: 20,
  reserved: 2,
  allocated: 0,
  quarantine: 0,
  available: 18,
  threshold: 5,
  lowStock: false,
  lowStockAlertActive: false,
  version: 4,
  updatedAt: "2026-12-24T10:00:00Z",
};

const LOOMCRAFT_ITEM: InventoryItemResponse = {
  ...KITROOM_ITEM,
  id: "inv-lc-1",
  locationId: "loc-lc-origin",
  locationCode: "MUM-STUDIO",
  locationName: "Mumbai Studio",
  productId: "prod-lc-1",
  productTitle: "Loomcraft Shared Tee",
  variantId: "var-lc-alpha",
  onHand: 5,
  reserved: 1,
  allocated: 0,
  quarantine: 1,
  available: 4,
  threshold: 5,
  lowStock: true,
  lowStockAlertActive: true,
  version: 2,
};

const EMPTY_MOVEMENTS: StockMovementPageResponse = {
  items: [],
  hasMore: false,
};

function renderWithRouter(apiClient = createMockMerchantApiClient(), initialEntry = "/inventory") {
  const queryClient = createMerchantQueryClient();
  return render(
    <MemoryRouter initialEntries={[initialEntry]}>
      <AppProviders
        config={{ appEnv: "development", apiBaseUrl: "/api/v1", isProduction: false }}
        apiClient={apiClient}
        queryClient={queryClient}
      >
        <AppRouter />
      </AppProviders>
    </MemoryRouter>,
  );
}

function jsonResponse(status: number, body: unknown, headers?: Record<string, string>) {
  return new Response(JSON.stringify(body), {
    status,
    headers: {
      "Content-Type": "application/json",
      ...headers,
    },
  });
}

describe("Phase 9C.5 — inventory RBAC, workspace isolation, catalog integration, and error recovery", () => {
  afterEach(() => {
    cleanup();
    vi.restoreAllMocks();
    window.localStorage.clear();
    window.sessionStorage.clear();
  });

  it("enforces role permissions for CATALOG and FINANCE+extra grants vs FULFILMENT across sidebar, routes, and actions", async () => {
    const requestSpy = vi.fn(async (path: string) => {
      if (path.startsWith(`/merchant/inventory/${KITROOM_INV_ID}/movements`)) {
        return EMPTY_MOVEMENTS;
      }
      if (path.startsWith(`/merchant/inventory/${KITROOM_INV_ID}`)) {
        return KITROOM_ITEM;
      }
      if (path.startsWith("/merchant/inventory")) {
        return { items: [KITROOM_ITEM], hasMore: false } satisfies InventoryPageResponse;
      }
      throw new Error(`Unexpected path: ${path}`);
    });

    // 1) CATALOG role: Inventory nav hidden, direct /inventory blocked without fetching inventory API
    const catalogClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [CATALOG_WS] })),
      request: requestSpy as never,
    });
    const viewCatalog = renderWithRouter(catalogClient, `/inventory/${KITROOM_INV_ID}`);
    await waitFor(
      () => {
        expect(screen.getByText("Permission required")).toBeInTheDocument();
      },
      { timeout: 5000 },
    );
    const navCatalog = screen.getByRole("navigation", {
      name: "Merchant workspace navigation",
    });
    expect(within(navCatalog).queryByRole("link", { name: "Inventory" })).not.toBeInTheDocument();
    expect(requestSpy).not.toHaveBeenCalled();
    viewCatalog.unmount();

    // 2) FINANCE role with REFUND_INITIATE / FINANCE_EXPORT / THEME_PUBLISH extra grants still cannot open /inventory
    const financeClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [FINANCE_EXTRA_GRANT_WS] })),
      request: requestSpy as never,
    });
    const viewFinance = renderWithRouter(financeClient, "/inventory");
    await waitFor(
      () => {
        expect(screen.getByText("Permission required")).toBeInTheDocument();
      },
      { timeout: 5000 },
    );
    const navFinance = screen.getByRole("navigation", {
      name: "Merchant workspace navigation",
    });
    expect(within(navFinance).queryByRole("link", { name: "Inventory" })).not.toBeInTheDocument();
    expect(requestSpy).not.toHaveBeenCalled();
    viewFinance.unmount();

    // 3) FULFILMENT role: sees Inventory nav & detail, sees Adjust stock (damage write-off only), no Edit threshold
    const fulfilmentClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [FULFILMENT_WS] })),
      request: requestSpy as never,
    });
    renderWithRouter(fulfilmentClient, `/inventory/${KITROOM_INV_ID}`);
    const navFulfilment = await screen.findByRole(
      "navigation",
      { name: "Merchant workspace navigation" },
      { timeout: 5000 },
    );
    expect(within(navFulfilment).getByRole("link", { name: "Inventory" })).toBeInTheDocument();

    expect(
      await screen.findByRole(
        "heading",
        { level: 1, name: "Kitroom Shared Tee" },
        { timeout: 5000 },
      ),
    ).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Edit threshold" })).not.toBeInTheDocument();
    expect(screen.getByRole("link", { name: "View product" })).toHaveAttribute(
      "href",
      `/products/${ARCHIVED_PRODUCT_ID}`,
    );

    fireEvent.click(screen.getByRole("button", { name: "Adjust stock" }));
    const dialog = await screen.findByRole("dialog", { name: "Adjust stock" });
    const reasonSelect = within(dialog).getByLabelText(/^Adjustment reason/i) as HTMLSelectElement;
    const optionValues = Array.from(reasonSelect.options).map((o) => o.value);
    expect(optionValues).toEqual(["", "DAMAGE_WRITE_OFF"]);
  }, 15000);

  it("wires permission-gated Catalog -> Inventory links across active and archived variants", async () => {
    const requestBase = {
      request: vi.fn(async (path: string) => {
        if (path.includes("/variants")) {
          return { items: [VARIANT_ALPHA] };
        }
        if (path.includes("/attributes")) {
          return { items: [] };
        }
        if (path.includes(`/products/${ARCHIVED_PRODUCT_ID}`)) {
          return ARCHIVED_PRODUCT;
        }
        return { items: [], hasMore: false };
      }) as never,
    };

    // CATALOG role: read-only archived variant hides Edit AND hides Inventory link
    const catalogClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [CATALOG_WS] })),
      ...requestBase,
    });
    const catalogView = render(
      <MemoryRouter initialEntries={[`/products/${ARCHIVED_PRODUCT_ID}`]}>
        <AppProviders
          config={{ appEnv: "development", apiBaseUrl: "/api/v1", isProduction: false }}
          apiClient={catalogClient}
          queryClient={createMerchantQueryClient()}
        >
          <ProductVariantsSection
            tenantId={KITROOM_ID}
            productId={ARCHIVED_PRODUCT_ID}
            productSlug={ARCHIVED_PRODUCT_SLUG}
            isArchived
            readOnly
          />
        </AppProviders>
      </MemoryRouter>,
    );
    expect(await screen.findByText("SHARED-TSHIRT", {}, { timeout: 5000 })).toBeInTheDocument();
    expect(screen.queryByRole("link", { name: "Inventory" })).not.toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Edit" })).not.toBeInTheDocument();
    catalogView.unmount();

    // FULFILMENT / MANAGER role on archived product: Inventory link remains visible & passes variantId query
    const fulfilmentClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [FULFILMENT_WS] })),
      ...requestBase,
    });
    render(
      <MemoryRouter initialEntries={[`/products/${ARCHIVED_PRODUCT_ID}`]}>
        <AppProviders
          config={{ appEnv: "development", apiBaseUrl: "/api/v1", isProduction: false }}
          apiClient={fulfilmentClient}
          queryClient={createMerchantQueryClient()}
        >
          <ProductVariantsSection
            tenantId={KITROOM_ID}
            productId={ARCHIVED_PRODUCT_ID}
            productSlug={ARCHIVED_PRODUCT_SLUG}
            isArchived
            readOnly
          />
        </AppProviders>
      </MemoryRouter>,
    );
    const invLink = await screen.findByRole("link", { name: "Inventory" }, { timeout: 5000 });
    expect(invLink).toHaveAttribute(
      "href",
      `/inventory?variantId=${encodeURIComponent(VARIANT_ALPHA_ID)}`,
    );
  }, 15000);

  it("strips tenant-scoped inventory query params on workspace switch and isolates same-SKU caches, membership revocation, and session expiry", async () => {
    expect(
      resolveSafeWorkspaceRoute(
        "/inventory",
        "?variantId=var-kr-alpha&locationId=loc-1&productId=prod-1&lowStock=true&cursor=cur-1&limit=25",
      ),
    ).toBe("/inventory?lowStock=true&limit=25");

    let activeSession = true;
    let revokedKitroomMembership = false;

    const fetchSpy = vi.spyOn(globalThis, "fetch").mockImplementation(async (input, init) => {
      const rawUrl =
        typeof input === "string"
          ? input
          : input instanceof URL
            ? input.toString()
            : (input as Request).url;
      const parsed = new URL(rawUrl, "http://localhost");
      const path = `${parsed.pathname.replace(/^\/api\/v1/, "")}${parsed.search}`;
      const headers = new Headers(init?.headers);
      const tenantHeader = headers.get("X-Tenant-Id");

      if (parsed.pathname.endsWith("/auth/csrf")) {
        return jsonResponse(200, {
          csrfToken: "csrf-live-9c5",
          headerName: "X-CSRF-Token",
          audience: "MERCHANT",
        });
      }
      if (parsed.pathname.endsWith("/auth/session")) {
        if (!activeSession) {
          return jsonResponse(401, {
            status: 401,
            code: "AUTHENTICATION_REQUIRED",
            title: "Session expired",
            detail: "Your session has expired.",
          });
        }
        return jsonResponse(200, AUTHENTICATED_SESSION_FIXTURE);
      }
      if (parsed.pathname.endsWith("/auth/workspaces")) {
        return jsonResponse(200, {
          workspaces: revokedKitroomMembership
            ? [LOOMCRAFT_MANAGER_WS]
            : [MANAGER_WS, LOOMCRAFT_MANAGER_WS],
        });
      }
      if (path.startsWith("/merchant/inventory")) {
        if (!activeSession) {
          return jsonResponse(401, {
            status: 401,
            code: "AUTHENTICATION_REQUIRED",
            title: "Session expired",
            detail: "Your session has expired.",
          });
        }
        if (tenantHeader === KITROOM_ID && revokedKitroomMembership) {
          return jsonResponse(403, {
            status: 403,
            code: "MEMBERSHIP_REQUIRED",
            title: "Membership revoked",
            detail: "Your membership in the active workspace is no longer active.",
          });
        }
        const item = tenantHeader === LOOMCRAFT_ID ? LOOMCRAFT_ITEM : KITROOM_ITEM;
        if (path.startsWith(`/merchant/inventory/${item.id}/movements`)) {
          return jsonResponse(200, EMPTY_MOVEMENTS);
        }
        if (path.startsWith(`/merchant/inventory/${item.id}`)) {
          return jsonResponse(200, item);
        }
        return jsonResponse(200, {
          items: [item],
          hasMore: false,
        } satisfies InventoryPageResponse);
      }
      if (parsed.pathname === `/api/v1/merchant/products/${ARCHIVED_PRODUCT_ID}/variants`) {
        return jsonResponse(200, { items: [VARIANT_ALPHA] });
      }
      if (parsed.pathname === `/api/v1/merchant/products/${ARCHIVED_PRODUCT_ID}`) {
        return jsonResponse(200, { ...ARCHIVED_PRODUCT, status: "PUBLISHED" });
      }
      if (parsed.pathname === "/api/v1/merchant/products") {
        return jsonResponse(200, {
          items: [{ ...ARCHIVED_PRODUCT, status: "PUBLISHED" }],
          hasMore: false,
        });
      }
      if (parsed.pathname.startsWith("/api/v1/merchant/")) {
        return jsonResponse(200, { items: [], hasMore: false });
      }
      return jsonResponse(404, {
        status: 404,
        code: "NOT_FOUND",
        title: "Not found",
        detail: path,
      });
    });

    const queryClient = createMerchantQueryClient();
    render(
      <MemoryRouter initialEntries={["/products"]}>
        <AppProviders
          config={{ appEnv: "development", apiBaseUrl: "/api/v1", isProduction: false }}
          queryClient={queryClient}
        >
          <AppRouter />
        </AppProviders>
      </MemoryRouter>,
    );

    // Initially two workspaces -> select Kitroom, open product variant, and jump into /inventory?variantId=...
    await waitFor(
      () => {
        expect(
          screen.getByRole("heading", { level: 1, name: /select a workspace/i }),
        ).toBeInTheDocument();
      },
      { timeout: 5000 },
    );
    fireEvent.click(screen.getByRole("button", { name: /kitroom/i }));

    const productEditLink = await screen.findByRole("link", { name: "Edit" }, { timeout: 5000 });
    fireEvent.click(productEditLink);

    const variantsTab = await screen.findByRole(
      "tab",
      { name: "Variants & SKUs" },
      { timeout: 5000 },
    );
    fireEvent.click(variantsTab);

    const variantInventoryLink = await within(screen.getByRole("main")).findByRole(
      "link",
      { name: "Inventory" },
      { timeout: 5000 },
    );
    fireEvent.click(variantInventoryLink);

    expect(
      await screen.findByText("Kitroom Shared Tee", {}, { timeout: 5000 }),
    ).toBeInTheDocument();
    expect(screen.getByText("Filtered to a specific SKU variant")).toBeInTheDocument();
    expect(
      fetchSpy.mock.calls.some(
        ([u, req]) =>
          String(u).includes("variantId=var-kr-alpha") &&
          new Headers(req?.headers).get("X-Tenant-Id") === KITROOM_ID,
      ),
    ).toBe(true);

    // Switch to Loomcraft Goods via WorkspaceSwitcher menu -> variantId must NOT leak into Loomcraft!
    fireEvent.click(screen.getByRole("button", { name: /switch workspace/i }));
    const loomMenuOption = await screen.findByRole("menuitemradio", {
      name: /loomcraft goods/i,
    });
    fireEvent.click(loomMenuOption);

    expect(
      await screen.findByText("Loomcraft Shared Tee", {}, { timeout: 5000 }),
    ).toBeInTheDocument();
    expect(screen.queryByText("Kitroom Shared Tee")).not.toBeInTheDocument();
    expect(screen.queryByText("Filtered to a specific SKU variant")).not.toBeInTheDocument();
    const loomCalls = fetchSpy.mock.calls.filter(
      ([u, req]) =>
        String(u).includes("/merchant/inventory") &&
        new Headers(req?.headers).get("X-Tenant-Id") === LOOMCRAFT_ID,
    );
    expect(loomCalls.length).toBeGreaterThan(0);
    expect(loomCalls.some(([u]) => String(u).includes("var-kr-alpha"))).toBe(false);

    // Switch back to Kitroom, revoke membership, refresh -> WorkspaceSelectionPage ("Workspace access removed")
    fireEvent.click(screen.getByRole("button", { name: /switch workspace/i }));
    fireEvent.click(await screen.findByRole("menuitemradio", { name: /kitroom/i }));
    expect(
      await screen.findByText("Kitroom Shared Tee", {}, { timeout: 5000 }),
    ).toBeInTheDocument();

    revokedKitroomMembership = true;
    fireEvent.click(screen.getByRole("button", { name: "Refresh" }));
    await waitFor(
      () => {
        expect(
          screen.getByRole("heading", { level: 1, name: /workspace access removed/i }),
        ).toBeInTheDocument();
      },
      { timeout: 5000 },
    );
    expect(screen.queryByText("Kitroom Shared Tee")).not.toBeInTheDocument();

    // Open remaining Loomcraft workspace, then trigger 401 session expiry on inventory refresh
    fireEvent.click(screen.getByRole("button", { name: /loomcraft goods/i }));
    expect(
      await screen.findByText("Loomcraft Shared Tee", {}, { timeout: 5000 }),
    ).toBeInTheDocument();

    activeSession = false;
    fireEvent.click(screen.getByRole("button", { name: "Refresh" }));
    await waitFor(
      () => {
        expect(screen.getByRole("heading", { name: /sign in/i })).toBeInTheDocument();
      },
      { timeout: 5000 },
    );
  }, 15000);

  it("handles 429 rate limits and lost-response uncertainty cleanly without duplicate adjustment retries", async () => {
    let postAttempt = 0;
    const apiClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [MANAGER_WS] })),
      request: vi.fn(async (path: string, opts?: { method?: string }) => {
        if (path === "/merchant/inventory/adjustments" && opts?.method === "POST") {
          postAttempt += 1;
          if (postAttempt === 1) {
            throw new MerchantApiError({
              kind: "RATE_LIMITED",
              status: 429,
              code: "RATE_LIMITED",
              title: "Too many requests",
              detail: "Too many adjustment requests. Please retry after 30 seconds.",
              retryAfterSeconds: 30,
              retryable: true,
            });
          }
          throw new MerchantApiError({
            kind: "SERVER_ERROR",
            status: 503,
            code: "SERVICE_UNAVAILABLE",
            title: "Gateway timeout",
            detail: "Upstream inventory timeout.",
            retryable: true,
          });
        }
        if (path.startsWith(`/merchant/inventory/${KITROOM_INV_ID}/movements`)) {
          return EMPTY_MOVEMENTS;
        }
        if (path.startsWith(`/merchant/inventory/${KITROOM_INV_ID}`)) {
          return KITROOM_ITEM;
        }
        return { items: [KITROOM_ITEM], hasMore: false };
      }) as never,
    });

    renderWithRouter(apiClient, `/inventory/${KITROOM_INV_ID}`);
    expect(
      await screen.findByRole(
        "heading",
        { level: 1, name: "Kitroom Shared Tee" },
        { timeout: 5000 },
      ),
    ).toBeInTheDocument();

    fireEvent.click(screen.getByRole("button", { name: "Adjust stock" }));
    const dialog = await screen.findByRole("dialog", { name: "Adjust stock" });
    fireEvent.change(within(dialog).getByLabelText(/^Adjustment reason/i), {
      target: { value: "RESTOCK" },
    });
    fireEvent.change(within(dialog).getByLabelText(/^Quantity change/i), {
      target: { value: "2" },
    });
    fireEvent.change(within(dialog).getByLabelText(/^Reason details/i), {
      target: { value: "Rate limit recovery check" },
    });

    fireEvent.click(within(dialog).getByRole("button", { name: "Save adjustment" }));
    expect(await within(dialog).findByText(/retry after 30 seconds/i)).toBeInTheDocument();
    expect(within(dialog).getByRole("button", { name: "Save adjustment" })).toBeEnabled();

    // Retry once -> 503 transitions into uncertain outcome warning (disables blind resubmits)
    fireEvent.click(within(dialog).getByRole("button", { name: "Save adjustment" }));
    expect(await within(dialog).findByText(/Adjustment outcome is uncertain/i)).toBeInTheDocument();
    expect(within(dialog).getByRole("button", { name: "Save adjustment" })).toBeDisabled();
  }, 15000);
});
