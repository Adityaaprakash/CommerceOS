import { afterEach, describe, expect, it, vi } from "vitest";
import { cleanup, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { MemoryRouter } from "react-router";
import type {
  ExchangeResponse,
  MerchantOrderDetailResponse,
  MerchantWorkspaceSummary,
  ReturnResponse,
  StockLocationListResponse,
} from "@commerceos/api-client";
import { AppProviders } from "../app/providers/AppProviders";
import { AppRouter } from "../app/routing/AppRouter";
import {
  computeExchangeTargetUnitPricePaise,
  getExchangeStatusMeta,
  getRemainingToInspectQty,
  getRemainingToReceiveQty,
  validateInspectionDisposition,
} from "../features/returns/returns-format";
import { MerchantApiError } from "../lib/api/errors";
import { createMerchantQueryClient } from "../lib/query/query-client";
import { createMockMerchantApiClient } from "./auth-test-helpers";

const KITROOM_ID = "11111111-1111-4111-8111-111111111111";
const ORDER_ID = "22222222-2222-4222-8222-222222222231";
const REPL_ORDER_ID = "22222222-2222-4222-8222-222222222232";
const ORDER_ITEM_PLAIN_ID = "33333333-3333-4333-8333-333333333331";
const ORDER_ITEM_CUSTOM_ID = "33333333-3333-4333-8333-333333333332";
const RETURN_ID = "55555555-5555-4555-8555-555555555561";
const RETURN_RTO_ID = "55555555-5555-4555-8555-555555555562";
const RITEM_PLAIN_ID = "55555555-5555-4555-8555-555555555571";
const RITEM_CUSTOM_ID = "55555555-5555-4555-8555-555555555572";
const LOC_ID = "66666666-6666-4666-8666-666666666671";
const PROD_JERSEY_ID = "77777777-7777-4777-8777-777777777771";
const VAR_JERSEY_M_ID = "88888888-8888-4888-8888-888888888871";
const VAR_JERSEY_L_ID = "88888888-8888-4888-8888-888888888872";
const EXCHANGE_ID = "99999999-9999-4999-8999-999999999971";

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

const STOCK_LOCATIONS: StockLocationListResponse = {
  items: [
    {
      id: LOC_ID,
      code: "BLR-HUB-1",
      name: "Bengaluru Central Hub",
      city: "Bengaluru",
      active: true,
    },
  ],
};

const SAMPLE_ORDER: MerchantOrderDetailResponse = {
  orderId: ORDER_ID,
  orderNumber: "ORD-2026-0193",
  status: "COMPLETED",
  paymentMethod: "PREPAID",
  ownershipType: "ACCOUNT",
  historicalCustomerExcluded: false,
  currency: "INR",
  subtotalPaise: 384800,
  discountPaise: 0,
  shippingPaise: 0,
  shippingDiscountPaise: 0,
  codFeePaise: 0,
  taxablePaise: 326102,
  cgstPaise: 29349,
  sgstPaise: 29349,
  utgstPaise: 0,
  igstPaise: 0,
  taxPaise: 58698,
  grandTotalPaise: 384800,
  exceptionFlag: false,
  createdAt: "2026-12-25T10:00:00Z",
  updatedAt: "2026-12-25T10:30:00Z",
  items: [
    {
      itemId: ORDER_ITEM_PLAIN_ID,
      productId: PROD_JERSEY_ID,
      variantId: VAR_JERSEY_M_ID,
      sku: "KR-JERSEY-M",
      title: "Match Jersey",
      optionSignature: "SIZE:M",
      orderedQty: 2,
      allocatedQty: 2,
      cancelledQty: 0,
      shippedQty: 2,
      deliveredQty: 2,
      returnedQty: 2,
      replacementQty: 0,
      refundedQty: 0,
      unitPricePaise: 184900,
      addonUnitTotalPaise: 0,
      configuredUnitPricePaise: 184900,
      addonTotalPaise: 0,
      lineSubtotalPaise: 369800,
      discountPaise: 0,
      taxablePaise: 313390,
      cgstPaise: 28205,
      sgstPaise: 28205,
      shippingPaise: 0,
      lineTotalPaise: 369800,
      addons: [],
    },
    {
      itemId: ORDER_ITEM_CUSTOM_ID,
      productId: PROD_JERSEY_ID,
      variantId: VAR_JERSEY_M_ID,
      sku: "KR-JERSEY-M",
      title: "Custom Player Jersey",
      optionSignature: "SIZE:M",
      orderedQty: 1,
      allocatedQty: 1,
      cancelledQty: 0,
      shippedQty: 1,
      deliveredQty: 1,
      returnedQty: 1,
      replacementQty: 0,
      refundedQty: 0,
      unitPricePaise: 184900,
      addonUnitTotalPaise: 15000,
      configuredUnitPricePaise: 199900,
      addonTotalPaise: 15000,
      lineSubtotalPaise: 199900,
      discountPaise: 0,
      taxablePaise: 169407,
      cgstPaise: 15246,
      sgstPaise: 15247,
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

function renderRoute(apiClient: ReturnType<typeof createMockMerchantApiClient>, route: string) {
  const queryClient = createMerchantQueryClient();
  return render(
    <MemoryRouter initialEntries={[route]}>
      <AppProviders queryClient={queryClient} apiClient={apiClient}>
        <AppRouter />
      </AppProviders>
    </MemoryRouter>,
  );
}

afterEach(() => {
  cleanup();
  window.localStorage.clear();
  window.sessionStorage.clear();
});

describe("Phase 9E.3 — physical receipt, inspection disposition, RTO continuity & exchanges", () => {
  it("enforces customized quarantine-only validation, quantity caps, exchange price parity & badge metadata", () => {
    expect(
      getRemainingToReceiveQty({ requestedQuantity: 2, approvedQuantity: 2, receivedQuantity: 1 }),
    ).toBe(1);
    expect(getRemainingToInspectQty({ receivedQuantity: 2, inspectedQuantity: 1 })).toBe(1);

    expect(
      validateInspectionDisposition({
        maxQty: 2,
        restockQty: 1,
        quarantineQty: 0,
        isCustomized: true,
        reason: "Defective stitch",
      }).ok,
    ).toBe(false);

    expect(
      validateInspectionDisposition({
        maxQty: 2,
        restockQty: 1,
        quarantineQty: 2,
        isCustomized: false,
        reason: "Exceeds max",
      }).ok,
    ).toBe(false);

    expect(
      validateInspectionDisposition({
        maxQty: 2,
        restockQty: 1,
        quarantineQty: 1,
        isCustomized: false,
        reason: "One clean, one torn hem",
      }),
    ).toEqual({ ok: true, reason: "One clean, one torn hem" });

    expect(computeExchangeTargetUnitPricePaise(184900, [15000])).toBe(199900);
    expect(getExchangeStatusMeta("STOCK_UNAVAILABLE_REFUND_FALLBACK")).toEqual({
      label: "Refund fallback pending",
      tone: "warning",
    });
  });

  it("allows FULFILMENT to receive & inspect with customized quarantine lock without hitting /exchanges, and locks duplicate retries on timeout", async () => {
    let returnState: ReturnResponse = {
      id: RETURN_ID,
      orderId: ORDER_ID,
      reason: "DEFECTIVE",
      requestedResolution: "EXCHANGE",
      status: "APPROVED",
      createdAt: "2026-12-25T11:00:00Z",
      updatedAt: "2026-12-25T11:05:00Z",
      items: [
        {
          id: RITEM_PLAIN_ID,
          orderItemId: ORDER_ITEM_PLAIN_ID,
          requestedQuantity: 2,
          approvedQuantity: 2,
          receivedQuantity: 0,
          inspectedQuantity: 0,
          restockQuantity: 0,
          quarantineQuantity: 0,
        },
        {
          id: RITEM_CUSTOM_ID,
          orderItemId: ORDER_ITEM_CUSTOM_ID,
          requestedQuantity: 1,
          approvedQuantity: 1,
          receivedQuantity: 1,
          inspectedQuantity: 0,
          restockQuantity: 0,
          quarantineQuantity: 0,
        },
      ],
    };

    const recordedCalls: string[] = [];
    let failReceiveTimeoutOnce = true;

    const request = vi.fn(async (path: string, opts?: { body?: Record<string, unknown> }) => {
      recordedCalls.push(path);
      if (path === `/merchant/returns/${RETURN_ID}`) return returnState;
      if (path === `/merchant/orders/${ORDER_ID}`) return SAMPLE_ORDER;
      if (path.startsWith("/merchant/stock-locations")) return STOCK_LOCATIONS;
      if (path === `/merchant/returns/${RETURN_ID}/receive`) {
        if (failReceiveTimeoutOnce) {
          failReceiveTimeoutOnce = false;
          throw new MerchantApiError({
            kind: "NETWORK",
            status: 0,
            code: "NETWORK_ERROR",
            title: "Network error",
            detail: "Timed out waiting for intake",
            traceId: "tr-recv-timeout",
            violations: [],
          });
        }
        returnState = {
          ...returnState,
          status: "RECEIVED",
          items: [{ ...returnState.items![0]!, receivedQuantity: 2 }, returnState.items![1]!],
        };
        return returnState;
      }
      if (path === `/merchant/returns/${RETURN_ID}/inspect`) {
        const body = opts?.body ?? {};
        expect(body.restockQuantity).toBe(0);
        expect(body.quarantineQuantity).toBe(1);
        returnState = {
          ...returnState,
          status: "RESOLUTION_PENDING",
          items: [
            returnState.items![0]!,
            {
              ...returnState.items![1]!,
              inspectedQuantity: 1,
              restockQuantity: 0,
              quarantineQuantity: 1,
            },
          ],
        };
        return returnState;
      }
      return {};
    });

    const fulClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [FULFILMENT_KITROOM] })),
      request: request as never,
    });

    renderRoute(fulClient, `/returns/${RETURN_ID}`);
    expect(
      await screen.findByRole("heading", { level: 1, name: /Return 55555555/i }, { timeout: 5000 }),
    ).toBeInTheDocument();

    expect(recordedCalls.some((p) => p.includes("/merchant/exchanges"))).toBe(false);
    expect(
      screen.queryByRole("button", { name: /Create equal-price exchange/i }),
    ).not.toBeInTheDocument();
    expect(
      screen.getByText(/Exchange and financial resolution records require ORDER_VIEW/i),
    ).toBeInTheDocument();

    // Open Receipt dialog -> timeout locks resubmit cleanly without double-posting
    fireEvent.click(screen.getByRole("button", { name: "Record physical receipt" }));
    const recvDlg = await screen.findByRole("dialog", { name: /Record physical return receipt/i });
    await waitFor(() =>
      expect(within(recvDlg).getByLabelText("Receiving stock location")).toHaveValue(LOC_ID),
    );
    fireEvent.click(within(recvDlg).getByRole("button", { name: "Confirm receipt" }));
    expect(await within(recvDlg).findByText(/Uncertain receipt outcome/i)).toBeInTheDocument();
    expect(
      within(recvDlg).queryByRole("button", { name: "Confirm receipt" }),
    ).not.toBeInTheDocument();
    fireEvent.click(within(recvDlg).getByRole("button", { name: "Refresh return state" }));

    // Retry physical receipt cleanly -> APPROVED transitions to RECEIVED
    fireEvent.click(screen.getByRole("button", { name: "Record physical receipt" }));
    const recvDlg2 = await screen.findByRole("dialog", { name: /Record physical return receipt/i });
    await waitFor(() =>
      expect(within(recvDlg2).getByLabelText("Receiving stock location")).toHaveValue(LOC_ID),
    );
    fireEvent.click(within(recvDlg2).getByRole("button", { name: "Confirm receipt" }));
    expect(
      await screen.findByRole("button", { name: "Inspect & dispose" }, { timeout: 5000 }),
    ).toBeInTheDocument();

    // Open Inspect dialog -> switch to customized line -> locks restockable to 0 & disabled!
    fireEvent.click(screen.getByRole("button", { name: "Inspect & dispose" }));
    const inspDlg = await screen.findByRole("dialog", {
      name: /Inspect return & record inventory disposition/i,
    });
    fireEvent.change(within(inspDlg).getByLabelText("Return item"), {
      target: { value: RITEM_CUSTOM_ID },
    });
    expect(
      await within(inspDlg).findByText(/Customized item — quarantine disposition only/i),
    ).toBeInTheDocument();
    const restockInput = within(inspDlg).getByLabelText("Restockable quantity");
    expect(restockInput).toBeDisabled();
    expect(restockInput).toHaveValue(0);

    fireEvent.change(within(inspDlg).getByLabelText(/Inspection disposition note/i), {
      target: { value: "Customized print defect; moved to quarantine" },
    });
    fireEvent.click(within(inspDlg).getByRole("button", { name: "Confirm disposition" }));
    await waitFor(() =>
      expect(screen.getByText(/Inspection disposition recorded cleanly/i)).toBeInTheDocument(),
    );
  }, 15_000);

  it("handles equal-price exchange creation, STOCK_UNAVAILABLE_REFUND_FALLBACK & OrderDetail RTO continuity", async () => {
    const retResolvedPending: ReturnResponse = {
      id: RETURN_ID,
      orderId: ORDER_ID,
      reason: "DEFECTIVE",
      requestedResolution: "EXCHANGE",
      status: "RESOLUTION_PENDING",
      createdAt: "2026-12-25T11:00:00Z",
      updatedAt: "2026-12-25T11:15:00Z",
      items: [
        {
          id: RITEM_PLAIN_ID,
          orderItemId: ORDER_ITEM_PLAIN_ID,
          requestedQuantity: 2,
          approvedQuantity: 2,
          receivedQuantity: 2,
          inspectedQuantity: 2,
          restockQuantity: 2,
          quarantineQuantity: 0,
        },
      ],
    };

    const rtoReturn: ReturnResponse = {
      id: RETURN_RTO_ID,
      orderId: ORDER_ID,
      reason: "OTHER",
      requestedResolution: "REFUND",
      status: "RECEIVED",
      resolutionReference:
        "rto:77777777-7777-4777-8777-777777777771:invoice:88888888-8888-4888-8888-888888888881",
      createdAt: "2026-12-25T12:00:00Z",
      updatedAt: "2026-12-25T12:05:00Z",
      items: [],
    };

    let mode: "CREATED" | "FALLBACK" = "CREATED";
    let exchangesList: ExchangeResponse[] = [];
    let lastExchangeIdempKey: string | undefined;

    const request = vi.fn(
      async (path: string, opts?: { idempotencyKey?: string; body?: Record<string, unknown> }) => {
        if (path === `/merchant/returns/${RETURN_ID}`) return retResolvedPending;
        if (path === `/merchant/orders/${ORDER_ID}`) {
          return {
            ...SAMPLE_ORDER,
            items: [SAMPLE_ORDER.items![0]!],
          };
        }
        if (path === `/merchant/orders/${REPL_ORDER_ID}`) {
          return {
            ...SAMPLE_ORDER,
            orderId: REPL_ORDER_ID,
            orderNumber: "ORD-2026-0194",
            grandTotalPaise: 0,
            subtotalPaise: 0,
            taxPaise: 0,
            taxablePaise: 0,
          };
        }
        if (path.startsWith("/merchant/products?status=PUBLISHED")) {
          return {
            items: [{ id: PROD_JERSEY_ID, title: "Match Jersey", status: "PUBLISHED" }],
            hasMore: false,
          };
        }
        if (path === `/merchant/products/${PROD_JERSEY_ID}/variants`) {
          return {
            items: [
              {
                id: VAR_JERSEY_M_ID,
                sku: "KR-JERSEY-M",
                optionSignature: "SIZE:M",
                pricePaise: 184900,
                active: true,
              },
              {
                id: VAR_JERSEY_L_ID,
                sku: "KR-JERSEY-L",
                optionSignature: "SIZE:L",
                pricePaise: 184900,
                active: true,
              },
            ],
          };
        }
        if (path === `/merchant/products/${PROD_JERSEY_ID}/addons`) {
          return { productId: PROD_JERSEY_ID, productVersion: 1, bindings: [] };
        }
        if (path === `/merchant/returns/${RETURN_ID}/exchange`) {
          lastExchangeIdempKey = opts?.idempotencyKey;
          const response: ExchangeResponse =
            mode === "FALLBACK"
              ? {
                  id: EXCHANGE_ID,
                  returnRequestId: RETURN_ID,
                  returnItemId: RITEM_PLAIN_ID,
                  originalOrderId: ORDER_ID,
                  quantity: 2,
                  status: "STOCK_UNAVAILABLE_REFUND_FALLBACK",
                  fallbackRecommended: true,
                  refundFallbackPending: true,
                  fallbackReason: "Replacement variant stock exhausted at warehouse origin.",
                }
              : {
                  id: EXCHANGE_ID,
                  returnRequestId: RETURN_ID,
                  returnItemId: RITEM_PLAIN_ID,
                  originalOrderId: ORDER_ID,
                  replacementOrderId: REPL_ORDER_ID,
                  replacementOrderDisplayNumber: "ORD-2026-0194",
                  quantity: 2,
                  status: "REPLACEMENT_CREATED",
                };
          exchangesList = [response];
          return response;
        }
        if (path === "/merchant/exchanges") return exchangesList;
        if (path.startsWith(`/merchant/returns?orderId=${ORDER_ID}`)) {
          return [retResolvedPending, rtoReturn];
        }
        if (path.startsWith(`/merchant/returns?orderId=${REPL_ORDER_ID}`)) return [];
        if (path.includes("/cancellation-requests")) return [];
        if (path.includes("/shipments")) return { orderId: ORDER_ID, items: [] };
        if (path.includes("/invoices")) return { items: [] };
        if (path.includes("/payments/orders/")) return { attempts: [] };
        return {};
      },
    );

    const mgrClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [MANAGER_KITROOM] })),
      request: request as never,
    });

    // 1. STOCK_UNAVAILABLE_REFUND_FALLBACK outcome handled cleanly
    mode = "FALLBACK";
    renderRoute(mgrClient, `/returns/${RETURN_ID}`);
    expect(
      await screen.findByRole("button", { name: "Create equal-price exchange" }, { timeout: 5000 }),
    ).toBeInTheDocument();
    fireEvent.click(screen.getByRole("button", { name: "Create equal-price exchange" }));
    const dlg1 = await screen.findByRole("dialog", {
      name: /Create equal-price replacement exchange/i,
    });
    await waitFor(() =>
      expect(within(dlg1).getByLabelText("Replacement variant")).toHaveValue(VAR_JERSEY_L_ID),
    );
    fireEvent.click(within(dlg1).getByRole("button", { name: "Confirm replacement exchange" }));
    expect(
      await within(dlg1).findByText(/Replacement stock unavailable — refund fallback pending/i),
    ).toBeInTheDocument();
    expect(lastExchangeIdempKey).toBeTruthy();

    cleanup();

    // 2. REPLACEMENT_CREATED outcome + zero-total replacement order continuity on OrderDetailPage
    mode = "CREATED";
    exchangesList = [];
    renderRoute(mgrClient, `/returns/${RETURN_ID}`);
    fireEvent.click(await screen.findByRole("button", { name: "Create equal-price exchange" }));
    const dlg2 = await screen.findByRole("dialog", {
      name: /Create equal-price replacement exchange/i,
    });
    await waitFor(() =>
      expect(within(dlg2).getByLabelText("Replacement variant")).toHaveValue(VAR_JERSEY_L_ID),
    );
    fireEvent.click(within(dlg2).getByRole("button", { name: "Confirm replacement exchange" }));
    expect(
      await within(dlg2).findByText(/Zero-total replacement order created/i),
    ).toBeInTheDocument();
    expect(within(dlg2).getByRole("link", { name: "ORD-2026-0194" })).toBeInTheDocument();

    cleanup();

    renderRoute(mgrClient, `/orders/${ORDER_ID}`);
    expect(
      await screen.findByRole("heading", { level: 1, name: "ORD-2026-0193" }, { timeout: 5000 }),
    ).toBeInTheDocument();
    expect(await screen.findByText("RTO")).toBeInTheDocument();
    expect(
      await screen.findByRole("link", { name: /Replacement ORD-2026-0194/i }),
    ).toBeInTheDocument();
  }, 15_000);
});
