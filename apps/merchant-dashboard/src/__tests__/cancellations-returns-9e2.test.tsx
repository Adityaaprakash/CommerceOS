import { afterEach, describe, expect, it, vi } from "vitest";
import { cleanup, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { MemoryRouter } from "react-router";
import type {
  CancellationResponse,
  MerchantOrderDetailResponse,
  MerchantWorkspaceSummary,
  ReturnResponse,
} from "@commerceos/api-client";
import { AppProviders } from "../app/providers/AppProviders";
import { AppRouter } from "../app/routing/AppRouter";
import {
  formatEvidenceBytes,
  getSafeEvidenceDownloadHref,
  parseRtoResolutionReference,
  validateReturnEvidenceFile,
  validateReturnReason,
} from "../features/returns/returns-format";
import { resolveSafeWorkspaceRoute } from "../features/workspace/workspace-routing";
import { createMerchantQueryClient } from "../lib/query/query-client";
import { createMockMerchantApiClient } from "./auth-test-helpers";

const KITROOM_ID = "11111111-1111-4111-8111-111111111111";
const ORDER_ID = "22222222-2222-4222-8222-222222222221";
const ORDER_ITEM_ID = "33333333-3333-4333-8333-333333333331";
const CANCEL_ID = "44444444-4444-4444-8444-444444444441";
const RETURN_ID = "55555555-5555-4555-8555-555555555551";
const RETURN_RTO_ID = "55555555-5555-4555-8555-555555555552";
const EV_APPROVED_ID = "66666666-6666-4666-8666-666666666661";
const EV_PENDING_ID = "66666666-6666-4666-8666-666666666662";
const EV_REJECTED_ID = "66666666-6666-4666-8666-666666666663";

const MANAGER_KITROOM: MerchantWorkspaceSummary = {
  tenantId: KITROOM_ID,
  name: "Kitroom",
  slug: "kitroom",
  systemRole: "MANAGER",
  effectivePermissions: [
    "ORDER_VIEW",
    "ORDER_FULFILMENT_VIEW",
    "ORDER_FULFIL_SHIP",
    "ORDER_CANCEL_APPROVE",
    "INVENTORY_FULFILMENT_ADJUST",
  ],
  extraPermissions: [],
  mfaMandatory: false,
};

const FULFILMENT_KITROOM: MerchantWorkspaceSummary = {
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

const CATALOG_KITROOM: MerchantWorkspaceSummary = {
  tenantId: KITROOM_ID,
  name: "Kitroom",
  slug: "kitroom",
  systemRole: "CATALOG",
  effectivePermissions: ["CATALOG_READ", "CATALOG_WRITE"],
  extraPermissions: [],
  mfaMandatory: false,
};

const SAMPLE_ORDER: MerchantOrderDetailResponse = {
  orderId: ORDER_ID,
  orderNumber: "ORD-2026-0092",
  status: "PROCESSING",
  paymentMethod: "PREPAID",
  ownershipType: "ACCOUNT",
  historicalCustomerExcluded: false,
  currency: "INR",
  subtotalPaise: 199900,
  discountPaise: 0,
  shippingPaise: 0,
  shippingDiscountPaise: 0,
  codFeePaise: 0,
  taxablePaise: 169407,
  cgstPaise: 15246,
  sgstPaise: 15247,
  utgstPaise: 0,
  igstPaise: 0,
  taxPaise: 30493,
  grandTotalPaise: 199900,
  exceptionFlag: false,
  createdAt: "2026-12-25T10:00:00Z",
  updatedAt: "2026-12-25T10:30:00Z",
  policy: { supplyType: "INTRASTATE" },
  items: [
    {
      itemId: ORDER_ITEM_ID,
      productId: "prod-1",
      variantId: "var-1",
      sku: "KR-JERSEY-M",
      title: "Match Jersey",
      optionSignature: "SIZE:M",
      orderedQty: 2,
      allocatedQty: 2,
      cancelledQty: 0,
      shippedQty: 0,
      deliveredQty: 2,
      returnedQty: 1,
      replacementQty: 0,
      refundedQty: 0,
      unitPricePaise: 184900,
      addonUnitTotalPaise: 15000,
      configuredUnitPricePaise: 199900,
      addonTotalPaise: 30000,
      lineSubtotalPaise: 199900,
      discountPaise: 0,
      taxablePaise: 169407,
      cgstPaise: 15246,
      sgstPaise: 15247,
      utgstPaise: 0,
      igstPaise: 0,
      shippingPaise: 0,
      lineTotalPaise: 199900,
      addons: [
        {
          addonCode: "SQUAD_NUMBER",
          label: "Back Number",
          inputValue: "07",
          type: "NUMBER",
          pricePaise: 15000,
        },
      ],
    },
  ],
};

const SAMPLE_RETURN: ReturnResponse = {
  id: RETURN_ID,
  orderId: ORDER_ID,
  reason: "DEFECTIVE",
  requestedResolution: "EXCHANGE",
  status: "REQUESTED",
  createdAt: "2026-12-25T11:00:00Z",
  updatedAt: "2026-12-25T11:05:00Z",
  items: [
    {
      id: "ritem-1",
      orderItemId: ORDER_ITEM_ID,
      requestedQuantity: 1,
      approvedQuantity: 0,
      receivedQuantity: 0,
      inspectedQuantity: 0,
      restockQuantity: 0,
      quarantineQuantity: 0,
    },
  ],
  evidence: [
    {
      id: EV_APPROVED_ID,
      contentType: "image/png",
      sizeBytes: 24576,
      status: "APPROVED",
      downloadable: true,
      createdAt: "2026-12-25T11:01:00Z",
    },
    {
      id: EV_PENDING_ID,
      contentType: "application/pdf",
      sizeBytes: 102400,
      status: "PENDING_SCAN",
      downloadable: false,
      createdAt: "2026-12-25T11:02:00Z",
    },
    {
      id: EV_REJECTED_ID,
      contentType: "image/jpeg",
      sizeBytes: 4096,
      status: "REJECTED",
      downloadable: false,
      createdAt: "2026-12-25T11:03:00Z",
    },
  ],
};

const RTO_RETURN: ReturnResponse = {
  id: RETURN_RTO_ID,
  orderId: ORDER_ID,
  reason: "OTHER",
  requestedResolution: "REFUND",
  resolutionReference:
    "rto:77777777-7777-4777-8777-777777777771:invoice:88888888-8888-4888-8888-888888888881",
  status: "RECEIVED",
  createdAt: "2026-12-25T12:00:00Z",
  updatedAt: "2026-12-25T12:10:00Z",
  items: [
    { id: "ritem-rto-1", orderItemId: ORDER_ITEM_ID, requestedQuantity: 1, receivedQuantity: 1 },
  ],
  evidence: [],
};

function renderRoute(apiClient = createMockMerchantApiClient(), initialEntry = "/returns") {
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

describe("Phase 9E.2 — cancellations, returns workspace & secure ClamAV evidence", () => {
  afterEach(() => {
    cleanup();
    vi.restoreAllMocks();
    window.localStorage.clear();
    window.sessionStorage.clear();
  });

  it("validates reasons, 10 MiB / MIME / extension evidence rules, RTO refs, signed URL safety & workspace switches", () => {
    expect(validateReturnReason("   ").ok).toBe(false);
    expect(validateReturnReason("ok\u202ebad").ok).toBe(false);
    expect(validateReturnReason("Approved after inspection")).toEqual({
      ok: true,
      value: "Approved after inspection",
    });

    expect(
      validateReturnEvidenceFile({ name: "bad.svg", type: "image/svg+xml", size: 200 }).ok,
    ).toBe(false);
    expect(
      validateReturnEvidenceFile({ name: "mismatch.png", type: "image/jpeg", size: 200 }).ok,
    ).toBe(false);
    expect(
      validateReturnEvidenceFile({
        name: "huge.pdf",
        type: "application/pdf",
        size: 10 * 1024 * 1024 + 1,
      }).ok,
    ).toBe(false);
    expect(
      validateReturnEvidenceFile({ name: "proof.pdf", type: "application/pdf", size: 1024 }).ok,
    ).toBe(true);

    expect(parseRtoResolutionReference(RTO_RETURN.resolutionReference)).toEqual({
      shipmentId: "77777777-7777-4777-8777-777777777771",
      invoiceId: "88888888-8888-4888-8888-888888888881",
    });
    expect(formatEvidenceBytes(24576)).toBe("24.0 KB");
    expect(getSafeEvidenceDownloadHref("http://cdn.example/f.png", false)).toBeNull();
    expect(getSafeEvidenceDownloadHref("https://cdn.example/f.png", false)).toBe(
      "https://cdn.example/f.png",
    );
    expect(resolveSafeWorkspaceRoute(`/returns/${RETURN_ID}`, "")).toBe("/returns");
  });

  it("handles post-pack cancellation decisions on OrderDetailPage with Idempotency-Key & FULFILMENT restriction", async () => {
    const calls: Array<{ path: string; idempotencyKey?: string }> = [];
    let approved = false;

    const request = vi.fn(async (path: string, opts?: { idempotencyKey?: string }) => {
      calls.push({ path, idempotencyKey: opts?.idempotencyKey });
      if (path === `/merchant/orders/${ORDER_ID}`) return SAMPLE_ORDER;
      if (path === `/merchant/orders/${ORDER_ID}/cancellation-requests`) {
        return [
          {
            id: CANCEL_ID,
            orderId: ORDER_ID,
            status: approved ? "RECOVERY_REQUIRED" : "PENDING_REVIEW",
            orderStatus: approved ? "CANCELLED" : "PROCESSING",
            financialRecoveryPending: approved,
            financialRecoveryReference: approved ? "refund-oblig-9e2" : undefined,
            items: [{ orderItemId: ORDER_ITEM_ID, quantity: 2 }],
            createdAt: "2026-12-25T10:25:00Z",
          } satisfies CancellationResponse,
        ];
      }
      if (path === `/merchant/cancellations/${CANCEL_ID}/approve`) {
        approved = true;
        return {
          id: CANCEL_ID,
          orderId: ORDER_ID,
          status: "RECOVERY_REQUIRED",
          financialRecoveryPending: true,
          financialRecoveryReference: "refund-oblig-9e2",
        } satisfies CancellationResponse;
      }
      if (path.startsWith(`/merchant/returns?orderId=${ORDER_ID}`)) return [SAMPLE_RETURN];
      if (path === `/merchant/orders/${ORDER_ID}/shipments`)
        return { orderId: ORDER_ID, items: [] };
      if (path === `/merchant/orders/${ORDER_ID}/invoices`) return { items: [] };
      if (path === `/merchant/payments/orders/${ORDER_ID}`) return { attempts: [] };
      return {};
    });

    const mgrClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [MANAGER_KITROOM] })),
      request: request as never,
    });

    renderRoute(mgrClient, `/orders/${ORDER_ID}`);
    expect(
      await screen.findByRole("heading", { level: 1, name: "ORD-2026-0092" }, { timeout: 5000 }),
    ).toBeInTheDocument();
    expect(await screen.findByRole("button", { name: "Approve cancellation" })).toBeInTheDocument();

    fireEvent.click(screen.getByRole("button", { name: "Approve cancellation" }));
    const dialog = await screen.findByRole("dialog");
    fireEvent.change(within(dialog).getByLabelText(/Decision reason/i), {
      target: { value: "Not dispatched yet; approved" },
    });
    fireEvent.click(within(dialog).getByRole("button", { name: "Confirm approval" }));

    await waitFor(() =>
      expect(
        screen.getByText(/Captured prepaid recovery obligation recorded/i),
      ).toBeInTheDocument(),
    );
    const approveCall = calls.find(
      (c) => c.path === `/merchant/cancellations/${CANCEL_ID}/approve`,
    );
    expect(approveCall?.idempotencyKey).toBeTruthy();

    cleanup();

    // FULFILMENT role never queries /cancellation-requests
    const fulCalls: string[] = [];
    const fulClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [FULFILMENT_KITROOM] })),
      request: vi.fn(async (path: string) => {
        fulCalls.push(path);
        if (path === `/merchant/orders/${ORDER_ID}`) return SAMPLE_ORDER;
        if (path === `/merchant/orders/${ORDER_ID}/shipments`)
          return { orderId: ORDER_ID, items: [] };
        if (path.startsWith(`/merchant/returns?orderId=${ORDER_ID}`)) return [SAMPLE_RETURN];
        return {};
      }) as never,
    });
    renderRoute(fulClient, `/orders/${ORDER_ID}`);
    expect(
      await screen.findByText("Cancellation records restricted", {}, { timeout: 5000 }),
    ).toBeInTheDocument();
    expect(fulCalls.some((p) => p.includes("cancellation-requests"))).toBe(false);
  }, 15_000);

  it("renders ReturnsPage + ReturnDetailPage with APPROVED-only signed evidence, customization warning, approval & RBAC", async () => {
    const openSpy = vi.spyOn(window, "open").mockImplementation(() => null);
    let approved = false;

    const request = vi.fn(async (path: string) => {
      if (path === "/merchant/returns") return [RTO_RETURN, SAMPLE_RETURN];
      if (path === `/merchant/returns/${RETURN_ID}`) {
        return approved ? { ...SAMPLE_RETURN, status: "APPROVED" } : SAMPLE_RETURN;
      }
      if (path === `/merchant/returns/${RETURN_ID}/approve`) {
        approved = true;
        return { ...SAMPLE_RETURN, status: "APPROVED" };
      }
      if (path === `/merchant/orders/${ORDER_ID}`) return SAMPLE_ORDER;
      if (path === `/merchant/returns/evidence/${EV_APPROVED_ID}/download`) {
        return {
          url: "https://media.commerceos.example/clean.png?sig=temp",
          expiresAt: "2026-12-25T11:10:00Z",
        };
      }
      return {};
    });

    const mgrClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [MANAGER_KITROOM] })),
      request: request as never,
    });

    renderRoute(mgrClient, "/returns");
    expect(
      await screen.findByRole("heading", { name: "Returns" }, { timeout: 5000 }),
    ).toBeInTheDocument();
    expect(await screen.findByText("RTO")).toBeInTheDocument();
    expect(screen.getByText(/1 clean, 1 scanning, 1 rejected/i)).toBeInTheDocument();

    // Filter to RTO only -> customer return row hides cleanly
    fireEvent.change(screen.getByLabelText("Return origin"), { target: { value: "RTO" } });
    expect(screen.queryByText(/1 clean/i)).not.toBeInTheDocument();
    fireEvent.click(screen.getByRole("button", { name: "Clear filters" }));

    const viewReturnLinks = screen.getAllByRole("link", { name: "View return" });
    const targetReturnLink = viewReturnLinks[1];
    expect(targetReturnLink).toBeDefined();
    fireEvent.click(targetReturnLink!);
    expect(
      await screen.findByText(/Customized item — quarantine disposition only/i, undefined, {
        timeout: 5000,
      }),
    ).toBeInTheDocument();

    // APPROVED has preview/download; PENDING_SCAN and REJECTED never offer download actions
    const openBtns = screen.getAllByRole("button", { name: /Open signed file/i });
    expect(openBtns).toHaveLength(1);
    expect(screen.getByText(/Security scan pending/i)).toBeInTheDocument();
    expect(
      screen.getByText(/Rejected by security validation or malware scan/i),
    ).toBeInTheDocument();

    const firstOpenBtn = openBtns[0];
    expect(firstOpenBtn).toBeDefined();
    fireEvent.click(firstOpenBtn!);
    await waitFor(() =>
      expect(openSpy).toHaveBeenCalledWith(
        "https://media.commerceos.example/clean.png?sig=temp",
        "_blank",
        "noopener,noreferrer",
      ),
    );
    expect(window.localStorage.length + window.sessionStorage.length).toBe(0);

    // Approve return via modal
    fireEvent.click(screen.getByRole("button", { name: "Approve return" }));
    const dialog = await screen.findByRole("dialog");
    fireEvent.change(within(dialog).getByLabelText(/Decision reason/i), {
      target: { value: "Valid manufacturing defect" },
    });
    fireEvent.click(within(dialog).getByRole("button", { name: "Confirm approval" }));
    await waitFor(() => expect(screen.getByText(/Return decision recorded/i)).toBeInTheDocument());

    cleanup();

    // CATALOG role blocked at /returns
    const catClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [CATALOG_KITROOM] })),
      request: vi.fn(async () => ({})) as never,
    });
    renderRoute(catClient, "/returns");
    expect(await screen.findByText("Permission required")).toBeInTheDocument();
  }, 15_000);
});
