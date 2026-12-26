import { afterEach, describe, expect, it, vi } from "vitest";
import { cleanup, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { MemoryRouter } from "react-router";
import type {
  MerchantOrderDetailResponse,
  MerchantRefundDetailResponse,
  MerchantWorkspaceSummary,
  OrderCreditNoteListResponse,
  OrderInvoiceResponse,
  OrderRefundSummaryResponse,
} from "@commerceos/api-client";
import { AppProviders } from "../app/providers/AppProviders";
import { AppRouter } from "../app/routing/AppRouter";
import {
  canExecutePendingGatewayRefund,
  canReconcileRefundCreditNotes,
  computePendingCommittedPaise,
  computeSucceededRefundedPaise,
  REFUND_STEP_UP_THRESHOLD_PAISE,
  safeAddPaise,
  validateOfflinePayoutRef,
  validateRefundReasonText,
} from "../features/orders/refund-format";
import { MerchantApiError } from "../lib/api/errors";
import { createMerchantQueryClient } from "../lib/query/query-client";
import { createMockMerchantApiClient } from "./auth-test-helpers";

const KITROOM_ID = "11111111-1111-4111-8111-111111111111";
const ORDER_ID = "22222222-2222-4222-8222-222222222241";
const ITEM_ID = "33333333-3333-4333-8333-333333333341";
const REFUND_PENDING_ID = "44444444-4444-4444-8444-444444444441";
const REFUND_DONE_ID = "44444444-4444-4444-8444-444444444442";
const INVOICE_ID = "55555555-5555-4555-8555-555555555541";
const CN_ID = "66666666-6666-4666-8666-666666666641";

const FINANCE_KITROOM: MerchantWorkspaceSummary = {
  tenantId: KITROOM_ID,
  name: "Kitroom",
  slug: "kitroom",
  systemRole: "FINANCE",
  effectivePermissions: ["ORDER_VIEW", "REFUND_INITIATE", "FINANCE_EXPORT"],
  extraPermissions: [],
  mfaMandatory: true,
};

const FULFILMENT_KITROOM: MerchantWorkspaceSummary = {
  tenantId: KITROOM_ID,
  name: "Kitroom",
  slug: "kitroom",
  systemRole: "FULFILMENT",
  effectivePermissions: [
    "ORDER_FULFILMENT_VIEW",
    "ORDER_FULFIL_SHIP",
    "INVENTORY_FULFILMENT_ADJUST",
  ],
  extraPermissions: [],
  mfaMandatory: false,
};

const PREPAID_ORDER: MerchantOrderDetailResponse = {
  orderId: ORDER_ID,
  orderNumber: "ORD-2026-0940",
  status: "COMPLETED",
  paymentMethod: "PREPAID",
  ownershipType: "ACCOUNT",
  historicalCustomerExcluded: false,
  currency: "INR",
  subtotalPaise: 700000,
  discountPaise: 0,
  shippingPaise: 0,
  shippingDiscountPaise: 0,
  codFeePaise: 0,
  taxablePaise: 593220,
  cgstPaise: 53390,
  sgstPaise: 53390,
  utgstPaise: 0,
  igstPaise: 0,
  taxPaise: 106780,
  grandTotalPaise: 700000,
  exceptionFlag: false,
  createdAt: "2026-12-26T05:00:00Z",
  updatedAt: "2026-12-26T05:30:00Z",
  items: [
    {
      itemId: ITEM_ID,
      sku: "KR-JACKET-L",
      title: "Track Shell Jacket",
      orderedQty: 2,
      allocatedQty: 2,
      cancelledQty: 0,
      shippedQty: 2,
      deliveredQty: 2,
      returnedQty: 1,
      replacementQty: 0,
      refundedQty: 0,
      unitPricePaise: 350000,
      discountPaise: 0,
      lineTotalPaise: 700000,
      taxablePaise: 593220,
    },
  ],
};

const COD_ORDER: MerchantOrderDetailResponse = {
  ...PREPAID_ORDER,
  paymentMethod: "COD",
  orderNumber: "ORD-2026-0941",
};

const PENDING_REFUND: MerchantRefundDetailResponse = {
  refundId: REFUND_PENDING_ID,
  orderId: ORDER_ID,
  refundChannel: "GATEWAY",
  refundSourceType: "SYSTEM_CANCELLATION",
  status: "REQUESTED",
  executionStage: "PENDING_CLAIM",
  outcomeUncertainty: "NONE",
  exceptionRequired: false,
  amountPaise: 50000,
  currency: "INR",
  reasonCode: "ORDER_CANCELLED",
  reason: "Pre-pack cancellation recovery",
  createdAt: "2026-12-26T06:00:00Z",
  updatedAt: "2026-12-26T06:00:00Z",
  items: [],
};

const SUCCEEDED_REFUND: MerchantRefundDetailResponse = {
  refundId: REFUND_DONE_ID,
  orderId: ORDER_ID,
  refundChannel: "GATEWAY",
  refundSourceType: "MERCHANT_MANUAL",
  status: "SUCCEEDED",
  executionStage: "COMPLETED",
  outcomeUncertainty: "NONE",
  exceptionRequired: false,
  amountPaise: 100000,
  currency: "INR",
  providerRefundId: "rfnd_test_9e4",
  reasonCode: "SERVICE_ADJUSTMENT",
  reason: "Initial partial refund",
  createdAt: "2026-12-26T05:45:00Z",
  resolvedAt: "2026-12-26T05:46:00Z",
  updatedAt: "2026-12-26T05:46:00Z",
  items: [],
};

const BASE_SUMMARY: OrderRefundSummaryResponse = {
  orderId: ORDER_ID,
  paymentMethod: "PREPAID",
  orderStatus: "COMPLETED",
  orderGrandTotalPaise: 700000,
  fundingCeilingPaise: 700000,
  committedRefundPaise: 150000,
  remainingRefundablePaise: 550000,
  maxShippingRefundPaise: 0,
  committedShippingPaise: 0,
  maxCodFeeRefundPaise: 0,
  committedCodFeePaise: 0,
  itemCapacities: [
    {
      orderItemId: ITEM_ID,
      skuSnapshot: "KR-JACKET-L",
      titleSnapshot: "Track Shell Jacket",
      orderedQty: 2,
      cancelledQty: 0,
      returnedQty: 1,
      replacementQty: 0,
      refundedQty: 0,
      remainingRefundableQty: 1,
      lineTotalPaise: 700000,
      committedRefundPaise: 100000,
      remainingRefundablePaise: 600000,
    },
  ],
  refunds: [PENDING_REFUND, SUCCEEDED_REFUND],
};

const SAMPLE_CN: OrderInvoiceResponse = {
  id: CN_ID,
  orderId: ORDER_ID,
  originalInvoiceId: INVOICE_ID,
  invoiceNumber: "CN-MAIN-00001",
  documentKind: "CREDIT_NOTE",
  fiscalSeries: "MAIN",
  pdfStatus: "READY",
  currency: "INR",
  taxablePaise: 84746,
  cgstPaise: 7627,
  sgstPaise: 7627,
  taxPaise: 15254,
  grandTotalPaise: 100000,
  issuedAt: "2026-12-26T05:47:00Z",
  downloadUrl: "https://storage.commerceos.example/credit-note.pdf?X-Amz-Signature=ok",
};

const SAMPLE_CN_LIST: OrderCreditNoteListResponse = {
  orderId: ORDER_ID,
  orderDisplayNumber: "ORD-2026-0940",
  totalInvoicedPaise: 700000,
  totalCreditedPaise: 100000,
  remainingCreditablePaise: 600000,
  creditNotes: [SAMPLE_CN],
  refundLinks: [
    {
      id: "77777777-7777-4777-8777-777777777741",
      refundId: REFUND_DONE_ID,
      originalInvoiceId: INVOICE_ID,
      originalInvoiceNumber: "INV-MAIN-00001",
      creditNoteId: CN_ID,
      creditNoteNumber: "CN-MAIN-00001",
      amountPaise: 100000,
      currency: "INR",
      createdAt: "2026-12-26T05:47:00Z",
    },
  ],
  invoiceBalances: [
    {
      invoiceId: INVOICE_ID,
      invoiceNumber: "INV-MAIN-00001",
      originalGrandTotalPaise: 700000,
      totalCreditedPaise: 100000,
      remainingCreditablePaise: 600000,
    },
  ],
};

function renderWithWorkspace(
  apiClient: ReturnType<typeof createMockMerchantApiClient>,
  initialPath: string,
) {
  const queryClient = createMerchantQueryClient();
  return render(
    <MemoryRouter initialEntries={[initialPath]}>
      <AppProviders apiClient={apiClient} queryClient={queryClient}>
        <AppRouter />
      </AppProviders>
    </MemoryRouter>,
  );
}

afterEach(() => {
  cleanup();
  vi.restoreAllMocks();
});

describe("refund-format helpers (Phase 9E.4)", () => {
  it("enforces exact ₹5,000 threshold, safe arithmetic, and input validations", () => {
    expect(REFUND_STEP_UP_THRESHOLD_PAISE).toBe(500_000);
    expect(computeSucceededRefundedPaise(BASE_SUMMARY)).toBe(100_000);
    expect(computePendingCommittedPaise(BASE_SUMMARY)).toBe(50_000);
    expect(safeAddPaise([100, 200])).toBe(300);
    expect(safeAddPaise([Number.MAX_SAFE_INTEGER, 1])).toBeNull();
    expect(validateRefundReasonText("   ").ok).toBe(false);
    expect(validateRefundReasonText("bad\u0000text").ok).toBe(false);
    expect(validateRefundReasonText("Damaged zip").ok).toBe(true);
    expect(validateOfflinePayoutRef("", true).ok).toBe(false);
    expect(validateOfflinePayoutRef("", false).ok).toBe(true);
    expect(validateOfflinePayoutRef("UTR-12345", true).ok).toBe(true);
    expect(canExecutePendingGatewayRefund(PENDING_REFUND)).toBe(true);
    expect(canExecutePendingGatewayRefund(SUCCEEDED_REFUND)).toBe(false);
    expect(canReconcileRefundCreditNotes(SUCCEEDED_REFUND)).toBe(true);
    expect(canReconcileRefundCreditNotes(PENDING_REFUND)).toBe(false);
  });
});

describe("OrderDetailPage refunds, ₹5,000 step-up MFA & credit notes (Phase 9E.4)", () => {
  it("renders cumulative balance, enforces ₹5,000 step-up MFA preserving Idempotency-Key, and downloads credit note PDF safely", async () => {
    const openSpy = vi.spyOn(window, "open").mockImplementation(() => null);
    const refundRequests: Array<{ key?: string; body?: unknown }> = [];
    let stepUpCalled = false;

    const apiClient = createMockMerchantApiClient({
      getSession: vi.fn().mockResolvedValue({
        authenticated: true,
        audience: "MERCHANT",
        authState: "AUTHENTICATED",
        userId: "u-fin",
        displayName: "Finance User",
        emailMasked: "f***@kitroom.example",
        emailVerified: true,
        mfaEnabled: true,
        csrfToken: "csrf-1",
      }),
      listAuthorizedWorkspaces: vi.fn().mockResolvedValue({ workspaces: [FINANCE_KITROOM] }),
      stepUpMfa: vi.fn().mockImplementation(async () => {
        stepUpCalled = true;
        return {
          csrfToken: "csrf-2",
          mfaVerifiedAt: "2026-12-26T06:10:00Z",
          stepUpExpiresAt: "2026-12-26T06:20:00Z",
        };
      }),
      request: vi
        .fn()
        .mockImplementation(
          async (
            path: string,
            opts?: { method?: string; idempotencyKey?: string; body?: unknown },
          ) => {
            if (path === `/merchant/orders/${ORDER_ID}`) return PREPAID_ORDER;
            if (path === `/merchant/orders/${ORDER_ID}/payments`)
              return { transactions: [], refunds: [] };
            if (path === `/merchant/orders/${ORDER_ID}/invoices`) return { items: [] };
            if (path === `/merchant/orders/${ORDER_ID}/cancellation-requests`) return [];
            if (path.startsWith("/merchant/returns?")) return [];
            if (path === "/merchant/exchanges") return [];
            if (path === `/merchant/orders/${ORDER_ID}/refunds` && opts?.method === "GET") {
              return BASE_SUMMARY;
            }
            if (path === `/merchant/orders/${ORDER_ID}/refunds` && opts?.method === "POST") {
              refundRequests.push({ key: opts.idempotencyKey, body: opts.body });
              return {
                ...SUCCEEDED_REFUND,
                refundId: "44444444-4444-4444-8444-444444444499",
                amountPaise: 500000,
                idempotentReplay: false,
              };
            }
            if (path === `/merchant/orders/${ORDER_ID}/credit-notes`) return SAMPLE_CN_LIST;
            if (path === `/merchant/credit-notes/${CN_ID}`) return SAMPLE_CN;
            throw new MerchantApiError({
              kind: "NOT_FOUND",
              status: 404,
              code: "NOT_FOUND",
              title: "Not found",
              detail: path,
              violations: [],
            });
          },
        ),
    });

    renderWithWorkspace(apiClient, `/orders/${ORDER_ID}`);

    const issueBtn = await screen.findByRole("button", { name: "Issue refund" }, { timeout: 5000 });
    const refundsSection = screen.getByRole("region", { name: "Refunds and balance capacity" });
    expect(within(refundsSection).getByText("₹7,000.00")).toBeTruthy();
    expect(within(refundsSection).getByText("₹5,500.00")).toBeTruthy();
    expect(await screen.findByText("CN-MAIN-00001")).toBeTruthy();
    expect(screen.getByText("INV-MAIN-00001")).toBeTruthy();

    // Open Issue refund modal and test excess rejection + exact ₹5,000.00 MFA step-up
    fireEvent.click(issueBtn);
    const dialog = await screen.findByRole("dialog", { name: /Issue prepaid gateway refund/i });
    const amountInput = within(dialog).getByLabelText(/Refund amount \(INR\)/i);
    const reasonInput = within(dialog).getByLabelText(/Audit reason note/i);

    // Excess refund (> ₹5,500.00) rejected cleanly without clamping
    fireEvent.change(amountInput, { target: { value: "6000.00" } });
    fireEvent.change(reasonInput, { target: { value: "Excess test" } });
    fireEvent.click(within(dialog).getByRole("button", { name: /Submit refund/i }));
    await within(dialog).findByText(/exceeds remaining refundable balance/i);
    expect((amountInput as HTMLInputElement).value).toBe("6000.00");

    // Exact ₹5,000.00 triggers Step-Up MFA before POST!
    fireEvent.change(amountInput, { target: { value: "5000.00" } });
    fireEvent.change(reasonInput, { target: { value: "High-value partial refund" } });
    fireEvent.click(within(dialog).getByRole("button", { name: /Verify MFA & submit refund/i }));

    const mfaDialog = await screen.findByRole("dialog", { name: /Verify your identity/i });
    fireEvent.change(within(mfaDialog).getByLabelText(/6-digit authenticator code/i), {
      target: { value: "123456" },
    });
    fireEvent.click(within(mfaDialog).getByRole("button", { name: /Verify & continue/i }));

    await waitFor(() => {
      expect(stepUpCalled).toBe(true);
      expect(refundRequests).toHaveLength(1);
    });
    expect(refundRequests[0]?.key).toBeTruthy();
    expect(refundRequests[0]?.body).toMatchObject({
      refundChannel: "GATEWAY",
      amountPaise: 500000,
      reason: "High-value partial refund",
    });

    // Download credit note PDF safely via fresh server lookup
    fireEvent.click(screen.getByRole("button", { name: "Download PDF" }));
    await waitFor(() => {
      expect(openSpy).toHaveBeenCalledWith(
        "https://storage.commerceos.example/credit-note.pdf?X-Amz-Signature=ok",
        "_blank",
        "noopener,noreferrer",
      );
    });
  });

  it("enforces offline COD reference and locks resubmit on uncertain 5xx response", async () => {
    const apiClient = createMockMerchantApiClient({
      getSession: vi.fn().mockResolvedValue({
        authenticated: true,
        audience: "MERCHANT",
        authState: "AUTHENTICATED",
        userId: "u-fin",
        displayName: "Finance User",
        emailMasked: "f***@kitroom.example",
        emailVerified: true,
        mfaEnabled: true,
        csrfToken: "csrf-1",
        stepUpExpiresAt: new Date(Date.now() + 10 * 60 * 1000).toISOString(),
      }),
      listAuthorizedWorkspaces: vi.fn().mockResolvedValue({ workspaces: [FINANCE_KITROOM] }),
      request: vi.fn().mockImplementation(async (path: string, opts?: { method?: string }) => {
        if (path === `/merchant/orders/${ORDER_ID}`) return COD_ORDER;
        if (path === `/merchant/orders/${ORDER_ID}/payments`)
          return { transactions: [], refunds: [] };
        if (path === `/merchant/orders/${ORDER_ID}/cod-collection`) {
          return {
            codCollectionId: "cod-1",
            orderId: ORDER_ID,
            status: "COLLECTED",
            expectedAmountPaise: 700000,
            collectedAmountPaise: 700000,
            currency: "INR",
          };
        }
        if (path === `/merchant/orders/${ORDER_ID}/invoices`) return { items: [] };
        if (path === `/merchant/orders/${ORDER_ID}/cancellation-requests`) return [];
        if (path.startsWith("/merchant/returns?")) return [];
        if (path === "/merchant/exchanges") return [];
        if (path === `/merchant/orders/${ORDER_ID}/refunds` && opts?.method === "GET") {
          return { ...BASE_SUMMARY, paymentMethod: "COD", refunds: [] };
        }
        if (path === `/merchant/orders/${ORDER_ID}/refunds` && opts?.method === "POST") {
          throw new MerchantApiError({
            kind: "SERVER_ERROR",
            status: 502,
            code: "BAD_GATEWAY",
            title: "Gateway error",
            detail: "Upstream timeout",
            violations: [],
          });
        }
        if (path === `/merchant/orders/${ORDER_ID}/credit-notes`) return SAMPLE_CN_LIST;
        throw new MerchantApiError({
          kind: "NOT_FOUND",
          status: 404,
          code: "NOT_FOUND",
          title: "Not found",
          detail: path,
          violations: [],
        });
      }),
    });

    renderWithWorkspace(apiClient, `/orders/${ORDER_ID}`);

    const issueBtn = await screen.findByRole("button", { name: "Issue refund" }, { timeout: 5000 });
    fireEvent.click(issueBtn);
    const dialog = await screen.findByRole("dialog", { name: /Issue offline COD refund/i });
    fireEvent.change(within(dialog).getByLabelText(/Refund amount \(INR\)/i), {
      target: { value: "1000.00" },
    });
    fireEvent.change(within(dialog).getByLabelText(/Audit reason note/i), {
      target: { value: "Partial COD adjustment" },
    });

    // Missing UTR blocked
    fireEvent.click(within(dialog).getByRole("button", { name: /Submit refund/i }));
    await within(dialog).findByText(/bank UTR, IMPS reference, or UPI transaction reference/i);

    // Fill UTR -> 502 locks resubmit button cleanly
    fireEvent.change(within(dialog).getByLabelText(/Payout ref \(UTR \/ UPI\)/i), {
      target: { value: "UTR-TEST-9E4" },
    });
    fireEvent.click(within(dialog).getByRole("button", { name: /Submit refund/i }));
    await within(dialog).findByText(/Refund outcome uncertain — do not resubmit blindly/i);
    expect(within(dialog).queryByRole("button", { name: /Submit refund/i })).toBeNull();
  });

  it("blocks FULFILMENT from calling refund or credit-note endpoints and hides mutation controls", async () => {
    const requestedPaths: string[] = [];
    const apiClient = createMockMerchantApiClient({
      getSession: vi.fn().mockResolvedValue({
        authenticated: true,
        audience: "MERCHANT",
        authState: "AUTHENTICATED",
        userId: "u-ful",
        displayName: "Fulfilment User",
        emailMasked: "u***@kitroom.example",
        emailVerified: true,
        mfaEnabled: false,
        csrfToken: "csrf-1",
      }),
      listAuthorizedWorkspaces: vi.fn().mockResolvedValue({ workspaces: [FULFILMENT_KITROOM] }),
      request: vi.fn().mockImplementation(async (path: string) => {
        requestedPaths.push(path);
        if (path === `/merchant/orders/${ORDER_ID}`) return PREPAID_ORDER;
        if (path === `/merchant/orders/${ORDER_ID}/shipments`) return { items: [] };
        if (path.startsWith("/merchant/returns?")) return [];
        throw new MerchantApiError({
          kind: "FORBIDDEN",
          status: 403,
          code: "FORBIDDEN",
          title: "Forbidden",
          detail: path,
          violations: [],
        });
      }),
    });

    renderWithWorkspace(apiClient, `/orders/${ORDER_ID}`);

    await screen.findByText("Refunds restricted");
    expect(screen.getByText("Credit notes restricted")).toBeTruthy();
    expect(screen.queryByRole("button", { name: "Issue refund" })).toBeNull();
    expect(requestedPaths.some((p) => p.includes("/refunds") || p.includes("/credit-notes"))).toBe(
      false,
    );
  });
});
