import { afterEach, describe, expect, it, vi } from "vitest";
import { cleanup, fireEvent, render, screen, within } from "@testing-library/react";
import { MemoryRouter } from "react-router";
import type {
  MerchantCodCollectionPageResponse,
  MerchantCodCollectionView,
  MerchantOrderDetailResponse,
  MerchantRefundListResponse,
  MerchantWorkspaceSummary,
  OrderPaymentSummaryResponse,
} from "@commerceos/api-client";
import { AppProviders } from "../app/providers/AppProviders";
import { AppRouter } from "../app/routing/AppRouter";
import { MerchantApiError } from "../lib/api/errors";
import { createMerchantQueryClient } from "../lib/query/query-client";
import { AUTHENTICATED_SESSION_FIXTURE, createMockMerchantApiClient } from "./auth-test-helpers";

const KITROOM_ID = "11111111-1111-4111-8111-111111111111";

const OWNER_WORKSPACE: MerchantWorkspaceSummary = {
  tenantId: KITROOM_ID,
  name: "Kitroom",
  slug: "kitroom",
  systemRole: "OWNER",
  effectivePermissions: [
    "ORDER_VIEW",
    "ORDER_FULFILMENT_VIEW",
    "ORDER_FULFIL_SHIP",
    "FINANCE_EXPORT",
  ],
  extraPermissions: [],
  mfaMandatory: true,
};

const MANAGER_WORKSPACE: MerchantWorkspaceSummary = {
  tenantId: KITROOM_ID,
  name: "Kitroom",
  slug: "kitroom",
  systemRole: "MANAGER",
  effectivePermissions: ["ORDER_VIEW", "ORDER_FULFILMENT_VIEW", "ORDER_FULFIL_SHIP"],
  extraPermissions: [],
  mfaMandatory: false,
};

const FULFILMENT_WORKSPACE: MerchantWorkspaceSummary = {
  tenantId: KITROOM_ID,
  name: "Kitroom",
  slug: "kitroom",
  systemRole: "FULFILMENT",
  effectivePermissions: ["ORDER_FULFILMENT_VIEW", "ORDER_FULFIL_SHIP"],
  extraPermissions: [],
  mfaMandatory: false,
};

const ORDER_COD: MerchantOrderDetailResponse = {
  orderId: "ord-cod-1",
  orderNumber: "ORD-2026-00105",
  status: "COMPLETED",
  paymentMethod: "COD",
  ownershipType: "GUEST",
  currency: "INR",
  subtotalPaise: 199900,
  discountPaise: 0,
  shippingPaise: 6000,
  shippingDiscountPaise: 0,
  codFeePaise: 4900,
  taxablePaise: 210800,
  cgstPaise: 0,
  sgstPaise: 0,
  utgstPaise: 0,
  igstPaise: 0,
  taxPaise: 0,
  grandTotalPaise: 210800,
  exceptionFlag: false,
  historicalCustomerExcluded: false,
  createdAt: "2026-12-25T09:00:00Z",
  items: [
    {
      itemId: "item-1",
      title: "Aero Training Knit Top",
      sku: "KR-ATKT-M",
      orderedQty: 1,
      allocatedQty: 1,
      shippedQty: 1,
      deliveredQty: 1,
      cancelledQty: 0,
      returnedQty: 0,
      unitPricePaise: 199900,
      lineTotalPaise: 199900,
      addons: [],
    },
  ],
  statusHistory: [],
};

function makeCod(status: MerchantCodCollectionView["status"]): MerchantCodCollectionView {
  return {
    codCollectionId: "cod-1",
    orderId: "ord-cod-1",
    status,
    expectedAmountPaise: 210800,
    collectedAmountPaise: status === "DUE" ? undefined : 210800,
    currency: "INR",
    collectionSource: status === "DUE" ? undefined : "COURIER",
    collectionEvidence: status === "DUE" ? undefined : "MANIFEST-BLR-42",
    collectedAt: status === "DUE" ? undefined : "2026-12-25T10:00:00Z",
    remittanceRef: status === "RECONCILED" ? "UTR-HDFC-001" : undefined,
    reconciledAt: status === "RECONCILED" ? "2026-12-25T11:00:00Z" : undefined,
  };
}

function renderAt(apiClient: ReturnType<typeof createMockMerchantApiClient>, path: string) {
  return render(
    <MemoryRouter initialEntries={[path]}>
      <AppProviders apiClient={apiClient} queryClient={createMerchantQueryClient()}>
        <AppRouter />
      </AppProviders>
    </MemoryRouter>,
  );
}

describe("Phase 9D.5 — COD collection, remittance reconciliation, exceptions & RBAC", () => {
  afterEach(() => {
    cleanup();
    vi.restoreAllMocks();
  });

  it("enforces exact INR amount, step-up MFA retry on MFA_STEP_UP_REQUIRED, Idempotency-Key, and FINANCE_EXPORT reconcile", async () => {
    let currentCod = makeCod("DUE");
    let firstCollect = true;
    const collectKeys: string[] = [];
    const reconcileKeys: string[] = [];
    const stepUpCalls: string[] = [];

    const apiClient = createMockMerchantApiClient({
      getSession: vi.fn(async () => ({
        ...AUTHENTICATED_SESSION_FIXTURE,
        stepUpExpiresAt: new Date(Date.now() + 300_000).toISOString(),
      })),
      stepUpMfa: vi.fn(async (body: { code: string }) => {
        stepUpCalls.push(body.code);
        return {
          mfaVerifiedAt: new Date().toISOString(),
          stepUpExpiresAt: new Date(Date.now() + 600_000).toISOString(),
        };
      }),
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [OWNER_WORKSPACE] })),
      request: vi.fn(
        async (path: string, opts: { method: string; idempotencyKey?: string; body?: unknown }) => {
          if (path === "/merchant/orders/ord-cod-1" && opts.method === "GET") return ORDER_COD;
          if (path === "/merchant/payments/orders/ord-cod-1") {
            return {
              orderId: "ord-cod-1",
              orderStatus: "COMPLETED",
              orderExceptionFlag: false,
              financialExceptionPresent: false,
              transactions: [],
              refunds: [],
              codCollection: currentCod,
            } satisfies OrderPaymentSummaryResponse;
          }
          if (path === "/merchant/orders/ord-cod-1/cod-collection") return currentCod;
          if (path === "/merchant/orders/ord-cod-1/shipments") return { items: [] };
          if (path === "/merchant/orders/ord-cod-1/invoices") return { items: [] };
          if (path === "/merchant/orders/ord-cod-1/cod-collect" && opts.method === "POST") {
            collectKeys.push(opts.idempotencyKey ?? "");
            if (firstCollect) {
              firstCollect = false;
              throw new MerchantApiError({
                kind: "MFA_STEP_UP_REQUIRED",
                status: 403,
                code: "MFA_STEP_UP_REQUIRED",
                title: "Recent MFA step-up required",
                detail: "Recent MFA step-up required.",
                violations: [],
              });
            }
            currentCod = makeCod("COLLECTED");
            return { ...currentCod, idempotentReplay: false };
          }
          if (path === "/merchant/orders/ord-cod-1/cod-reconcile" && opts.method === "POST") {
            reconcileKeys.push(opts.idempotencyKey ?? "");
            currentCod = makeCod("RECONCILED");
            return { ...currentCod, idempotentReplay: false };
          }
          throw new Error(`Unexpected request: ${opts.method} ${path}`);
        },
      ) as never,
    });

    renderAt(apiClient, "/orders/ord-cod-1");
    await screen.findByRole("heading", { level: 1, name: "ORD-2026-00105" }, { timeout: 10000 });
    fireEvent.click(await screen.findByRole("button", { name: "Record cash collected" }));

    const collectDlg = await screen.findByRole("dialog", { name: /Record COD cash collected/i });
    const amountField = within(collectDlg).getByLabelText(/Collected amount/i);
    fireEvent.change(amountField, { target: { value: "2000.00" } });
    fireEvent.change(within(collectDlg).getByLabelText(/Collection evidence/i), {
      target: { value: "MANIFEST-BLR-42" },
    });
    fireEvent.click(within(collectDlg).getByRole("button", { name: "Confirm cash collected" }));
    expect(
      await within(collectDlg).findByText(/must exactly match expected COD obligation/i),
    ).toBeInTheDocument();
    expect(collectKeys).toHaveLength(0);

    fireEvent.change(amountField, { target: { value: "2108.00" } });
    fireEvent.click(within(collectDlg).getByRole("button", { name: "Confirm cash collected" }));

    const stepUpDlg = await screen.findByRole("dialog", { name: /Verify your identity/i });
    fireEvent.change(within(stepUpDlg).getByLabelText(/6-digit authenticator code/i), {
      target: { value: "123456" },
    });
    fireEvent.click(within(stepUpDlg).getByRole("button", { name: /Verify & continue/i }));

    await screen.findByText(/COD cash collection recorded/i);
    expect(stepUpCalls).toEqual(["123456"]);
    expect(collectKeys).toHaveLength(2);
    expect(collectKeys[0]).toBeTruthy();
    expect(collectKeys[0]).toBe(collectKeys[1]);

    // Transition to RECONCILED with FINANCE_EXPORT
    fireEvent.click(await screen.findByRole("button", { name: "Reconcile remittance" }));
    const recDlg = await screen.findByRole("dialog", { name: /Reconcile COD remittance/i });
    fireEvent.change(within(recDlg).getByLabelText(/Bank remittance reference/i), {
      target: { value: "UTR-HDFC-001" },
    });
    fireEvent.click(
      within(recDlg).getByRole("button", { name: "Confirm remittance reconciliation" }),
    );
    await screen.findByText(/reconciled against remittance UTR-HDFC-001/i);
    expect(reconcileKeys).toHaveLength(1);
    expect(reconcileKeys[0]).toMatch(/^cod-reconcile-/);
  }, 15000);

  it("hides reconcile CTA for MANAGER without FINANCE_EXPORT and blocks FULFILMENT from reconciliation queues", async () => {
    const managerClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [MANAGER_WORKSPACE] })),
      request: vi.fn(async (path: string) => {
        if (path === "/merchant/orders/ord-cod-1") return ORDER_COD;
        if (path === "/merchant/payments/orders/ord-cod-1") {
          return {
            orderId: "ord-cod-1",
            orderStatus: "COMPLETED",
            orderExceptionFlag: false,
            financialExceptionPresent: false,
            transactions: [],
            refunds: [],
            codCollection: makeCod("COLLECTED"),
          };
        }
        if (path === "/merchant/orders/ord-cod-1/cod-collection") return makeCod("COLLECTED");
        if (path === "/merchant/orders/ord-cod-1/shipments") return { items: [] };
        if (path === "/merchant/orders/ord-cod-1/invoices") return { items: [] };
        throw new Error(`Unexpected MANAGER path: ${path}`);
      }) as never,
    });

    const { unmount } = renderAt(managerClient, "/orders/ord-cod-1");
    await screen.findByText("Remittance reconciliation requires FINANCE_EXPORT permission.");
    expect(screen.queryByRole("button", { name: "Reconcile remittance" })).not.toBeInTheDocument();
    unmount();

    const fulfilmentRequests: string[] = [];
    const fulfilmentClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [FULFILMENT_WORKSPACE] })),
      request: vi.fn(async (path: string) => {
        fulfilmentRequests.push(path);
        return { items: [], hasMore: false };
      }) as never,
    });

    renderAt(fulfilmentClient, "/orders/reconciliation");
    await screen.findByText("Access restricted");
    expect(fulfilmentRequests).toHaveLength(0);
  }, 15000);

  it("renders COD ledger and payment exception queue, recovers expired cursor, and blocks blind resubmit on uncertain collect", async () => {
    let cursorCall = 0;
    const apiClient = createMockMerchantApiClient({
      getSession: vi.fn(async () => ({
        ...AUTHENTICATED_SESSION_FIXTURE,
        stepUpExpiresAt: new Date(Date.now() + 300_000).toISOString(),
      })),
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [OWNER_WORKSPACE] })),
      request: vi.fn(async (path: string, opts: { method: string }) => {
        if (path.startsWith("/merchant/cod-collections")) {
          cursorCall += 1;
          if (cursorCall === 1) {
            return {
              items: [makeCod("DUE")],
              hasMore: true,
              nextCursor: "bad-cursor",
            } satisfies MerchantCodCollectionPageResponse;
          }
          if (path.includes("cursor=bad-cursor")) {
            throw new MerchantApiError({
              kind: "VALIDATION",
              status: 422,
              code: "INVALID_CURSOR",
              title: "Invalid cursor",
              detail: "Cursor expired.",
              violations: [{ pointer: "/cursor", message: "Invalid cursor" }],
            });
          }
          return {
            items: [makeCod("DUE")],
            hasMore: false,
          } satisfies MerchantCodCollectionPageResponse;
        }
        if (path.startsWith("/merchant/refunds")) {
          return {
            items: [
              {
                refundId: "rf-1",
                orderId: "ord-exc-9",
                providerPaymentId: "pay_mock_99",
                providerRefundId: "rfnd_mock_12",
                amountPaise: 149900,
                currency: "INR",
                status: "SUBMITTED",
                executionStage: "RECONCILIATION_REQUIRED",
                outcomeUncertainty: "TIMEOUT_AMBIGUOUS",
                exceptionRequired: true,
                reasonCode: "LATE_CAPTURE_OVERAGE",
                reason: "Late capture could not reserve sold-out inventory",
                attempts: 2,
                maxAttempts: 5,
                lastError: "Gateway lookup timeout",
                lastReconciledAt: "2026-12-25T10:30:00Z",
              },
            ],
          } satisfies MerchantRefundListResponse;
        }
        if (path === "/merchant/orders/ord-cod-1/cod-collect" && opts.method === "POST") {
          throw new MerchantApiError({
            kind: "NETWORK",
            status: 0,
            code: "NETWORK_ERROR",
            title: "Network error",
            detail: "Network timeout",
            violations: [],
          });
        }
        throw new Error(`Unexpected path: ${opts.method} ${path}`);
      }) as never,
    });

    renderAt(apiClient, "/orders/reconciliation");
    await screen.findByText("TIMEOUT AMBIGUOUS");
    expect(screen.getByText("Pay: pay_mock_99")).toBeInTheDocument();
    expect(screen.getByText("Ref: rfnd_mock_12")).toBeInTheDocument();
    expect(screen.getByText("2/5")).toBeInTheDocument();

    // Test expired cursor recovery
    fireEvent.click(await screen.findByRole("button", { name: "Next" }));
    await screen.findByText("Pagination cursor expired");
    fireEvent.click(screen.getByRole("button", { name: "Reset to first page" }));

    // Test uncertain outcome blind-resubmit block
    fireEvent.click(await screen.findByRole("button", { name: "Collect" }));
    const dlg = await screen.findByRole("dialog", { name: /Record COD cash collected/i });
    fireEvent.change(within(dlg).getByLabelText(/Collection evidence/i), {
      target: { value: "RECEIPT-99" },
    });
    fireEvent.click(within(dlg).getByRole("button", { name: "Confirm cash collected" }));
    await within(dlg).findByText(/Collection outcome uncertain — do not resubmit blindly/i);
    expect(
      within(dlg).queryByRole("button", { name: "Confirm cash collected" }),
    ).not.toBeInTheDocument();
  }, 15000);
});
