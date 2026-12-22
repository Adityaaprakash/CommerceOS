import * as React from "react";
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { beforeEach, describe, expect, it, vi } from "vitest";
import type {
  CancellationResponse,
  PrivacyRequestResponse,
  ReturnResponse,
  ShopperOrderDetailResponse,
} from "@commerceos/api-client";
import type { BrowserAfterSalesClient } from "../lib/after-sales/after-sales-client";
import type { BrowserPrivacyClient } from "../lib/privacy/privacy-client";
import { OrderAfterSalesPanel } from "../components/after-sales/OrderAfterSalesPanel";
import { ReturnCreateView } from "../components/after-sales/ReturnCreateView";
import { ReturnDetailView } from "../components/after-sales/ReturnDetailView";
import { PrivacyRequestsView } from "../components/privacy/PrivacyRequestsView";

const pushMock = vi.fn();
const refreshMock = vi.fn();

vi.mock("next/navigation", () => ({
  useRouter: () => ({ push: pushMock, refresh: refreshMock }),
}));

const ORDER_ID = "88888888-8888-4888-8888-888888888888";
const ITEM_ID = "11111111-1111-4111-8111-111111111111";
const RET_ID = "22222222-2222-4222-8222-222222222222";
const EV_ID = "33333333-3333-4333-8333-333333333333";

const ORDER_CONFIRMED: ShopperOrderDetailResponse = {
  orderId: ORDER_ID,
  orderNumber: "ORD-2026-00010",
  status: "CONFIRMED",
  paymentMethod: "COD",
  ownershipType: "ACCOUNT",
  exceptionFlag: false,
  currency: "INR",
  subtotalPaise: 100000,
  discountPaise: 0,
  shippingPaise: 6000,
  shippingDiscountPaise: 0,
  codFeePaise: 0,
  taxablePaise: 106000,
  cgstPaise: 0,
  sgstPaise: 0,
  utgstPaise: 0,
  igstPaise: 0,
  taxPaise: 0,
  grandTotalPaise: 106000,
  items: [
    {
      itemId: ITEM_ID,
      sku: "KR-JRS-M",
      title: "Matchday Jersey",
      optionSignature: "SIZE:M",
      orderedQty: 1,
      cancelledQty: 0,
      shippedQty: 0,
      deliveredQty: 0,
      returnedQty: 0,
      replacementQty: 0,
      refundedQty: 0,
      unitPricePaise: 100000,
      addonUnitTotalPaise: 0,
      configuredUnitPricePaise: 100000,
      discountPaise: 0,
      taxablePaise: 100000,
      taxPaise: 0,
      lineTotalPaise: 100000,
      addons: [],
    },
  ],
  statusHistory: [],
  createdAt: "2026-12-20T09:00:00Z",
  updatedAt: "2026-12-20T09:00:00Z",
};

const ORDER_DELIVERED: ShopperOrderDetailResponse = {
  ...ORDER_CONFIRMED,
  status: "COMPLETED",
  items: [{ ...ORDER_CONFIRMED.items![0]!, shippedQty: 1, deliveredQty: 1 }],
};

const RETURN_REQUESTED: ReturnResponse = {
  id: RET_ID,
  orderId: ORDER_ID,
  reason: "DEFECTIVE",
  requestedResolution: "REFUND",
  status: "REQUESTED",
  items: [
    {
      id: "44444444-4444-4444-8444-444444444444",
      orderItemId: ITEM_ID,
      requestedQuantity: 1,
      approvedQuantity: 0,
      receivedQuantity: 0,
      inspectedQuantity: 0,
      restockQuantity: 0,
      quarantineQuantity: 0,
    },
  ],
  idempotentReplay: false,
  createdAt: "2026-12-21T09:00:00Z",
  updatedAt: "2026-12-21T09:00:00Z",
};

function makeAfterSalesClient(
  overrides: Partial<BrowserAfterSalesClient> = {},
): BrowserAfterSalesClient {
  return {
    getCsrfToken: vi.fn(async () => ({
      csrfToken: "csrf-as-1",
      headerName: "X-CSRF-Token",
      audience: "SHOPPER" as const,
    })),
    listCancellations: vi.fn(async () => []),
    requestCancellation: vi.fn(
      async (): Promise<CancellationResponse> => ({
        id: "55555555-5555-4555-8555-555555555555",
        orderId: ORDER_ID,
        status: "APPLIED",
        orderStatus: "CANCELLED",
        items: [{ orderItemId: ITEM_ID, quantity: 1 }],
        financialRecoveryPending: false,
        idempotentReplay: false,
        createdAt: "2026-12-21T10:00:00Z",
      }),
    ),
    listReturns: vi.fn(async () => [RETURN_REQUESTED]),
    createReturn: vi.fn(async () => RETURN_REQUESTED),
    withdrawReturn: vi.fn(
      async (): Promise<ReturnResponse> => ({ ...RETURN_REQUESTED, status: "WITHDRAWN" }),
    ),
    initiateEvidenceUpload: vi.fn(async () => ({
      evidenceId: EV_ID,
      method: "POST",
      url: "https://storage.commerceos.local/quarantine",
      formFields: { key: "k1" },
      requiredHeaders: {},
      maxBytes: 10_485_760,
      expiresAt: "2026-12-21T11:00:00Z",
    })),
    uploadEvidenceToPresignedUrl: vi.fn(async () => undefined),
    completeEvidenceUpload: vi.fn(async () => undefined),
    downloadEvidence: vi.fn(async () => ({
      url: "https://storage.commerceos.local/approved/file.png?sig=ok",
      expiresAt: "2026-12-21T11:05:00Z",
    })),
    createExchange: vi.fn(),
    listExchanges: vi.fn(async () => []),
    ...overrides,
  };
}

function makePrivacyClient(overrides: Partial<BrowserPrivacyClient> = {}): BrowserPrivacyClient {
  return {
    getCsrfToken: vi.fn(async () => ({
      csrfToken: "csrf-priv-1",
      headerName: "X-CSRF-Token",
      audience: "SHOPPER" as const,
    })),
    listPrivacyRequests: vi.fn(async () => ({ items: [], hasMore: false })),
    submitPrivacyRequest: vi.fn(
      async (payload): Promise<PrivacyRequestResponse> => ({
        id: "66666666-6666-4666-8666-666666666666",
        customerId: "77777777-7777-4777-8777-777777777777",
        type: payload.type,
        status: "REQUESTED",
        operationKey: payload.operationKey,
        version: 1,
        createdAt: "2026-12-22T08:00:00Z",
        updatedAt: "2026-12-22T08:00:00Z",
        idempotentReplay: false,
      }),
    ),
    getPrivacyRequest: vi.fn(),
    exportPersonalData: vi.fn(),
    ...overrides,
  };
}

describe("Phase 8F.5 cancellations, returns, evidence & DPDP privacy flows", () => {
  beforeEach(() => {
    pushMock.mockReset();
    refreshMock.mockReset();
  });

  it("opens accessible cancellation dialog and submits idempotently", async () => {
    const client = makeAfterSalesClient();
    render(
      <OrderAfterSalesPanel
        order={ORDER_CONFIRMED}
        initialCancellations={[]}
        initialReturns={[]}
        initialExchanges={[]}
        clientFactory={() => client}
      />,
    );

    fireEvent.click(screen.getByRole("button", { name: /Request cancellation/i }));
    expect(screen.getByRole("dialog")).toBeVisible();
    fireEvent.change(screen.getByLabelText(/Reason for cancellation/i), {
      target: { value: "Ordered wrong size" },
    });
    fireEvent.click(screen.getByRole("button", { name: /Confirm cancellation/i }));

    expect(await screen.findByText(/Cancellation processed/i)).toBeVisible();
    expect(client.requestCancellation).toHaveBeenCalledWith(
      ORDER_ID,
      { reason: "Ordered wrong size" },
      expect.stringMatching(/^cos-cancel-/),
      "csrf-as-1",
    );
  });

  it("creates a return request for delivered items and navigates to return details", async () => {
    const client = makeAfterSalesClient();
    render(<ReturnCreateView order={ORDER_DELIVERED} clientFactory={() => client} />);

    fireEvent.click(screen.getByRole("button", { name: /Submit return request/i }));
    await waitFor(() =>
      expect(client.createReturn).toHaveBeenCalledWith(
        ORDER_ID,
        {
          reason: "DEFECTIVE",
          requestedResolution: "REFUND",
          items: [{ orderItemId: ITEM_ID, quantity: 1 }],
        },
        expect.stringMatching(/^cos-return-/),
        "csrf-as-1",
      ),
    );
    expect(pushMock).toHaveBeenCalledWith(`/account/returns/${RET_ID}?orderId=${ORDER_ID}`);
  });

  it("handles private evidence upload/scan failure honestly without leaking download links", async () => {
    const client = makeAfterSalesClient({
      completeEvidenceUpload: vi.fn(async () => {
        throw new Error("Scanner offline");
      }),
    });
    render(
      <ReturnDetailView
        order={ORDER_DELIVERED}
        initialReturn={RETURN_REQUESTED}
        exchanges={[]}
        clientFactory={() => client}
      />,
    );

    const file = new File([new Uint8Array([0x89, 0x50, 0x4e, 0x47])], "photo.png", {
      type: "image/png",
    });
    fireEvent.change(screen.getByLabelText(/Add evidence file/i), { target: { files: [file] } });

    expect(await screen.findByText(/Evidence not approved/i)).toBeVisible();
    expect(screen.queryByRole("link", { name: /Download/i })).toBeNull();
  });

  it("renders persisted evidence after reload without exposing storage internals and fetches signed URLs only on demand", async () => {
    const client = makeAfterSalesClient();
    const openSpy = vi.spyOn(window, "open").mockImplementation(() => null);
    const persisted: ReturnResponse = {
      ...RETURN_REQUESTED,
      evidence: [
        {
          id: "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
          contentType: "image/png",
          sizeBytes: 2048,
          status: "APPROVED",
          downloadable: true,
          createdAt: "2026-12-21T09:30:00Z",
        },
        {
          id: "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
          contentType: "application/pdf",
          sizeBytes: 4096,
          status: "REJECTED",
          downloadable: false,
          createdAt: "2026-12-21T09:31:00Z",
        },
      ],
    };
    const { container } = render(
      <ReturnDetailView
        order={ORDER_DELIVERED}
        initialReturn={persisted}
        exchanges={[]}
        clientFactory={() => client}
      />,
    );
    const list = container.querySelector('[data-slot="return-persisted-evidence"]');
    expect(list).not.toBeNull();
    expect(screen.getByText(/Scan passed\. Private file approved\./i)).toBeVisible();
    expect(screen.getByText(/Not approved by the malware scanner/i)).toBeVisible();
    expect(container.innerHTML).not.toMatch(/objectKey|quarantineKey|sha256|sig=/i);
    expect(client.downloadEvidence).not.toHaveBeenCalled();
    expect(screen.getAllByRole("button", { name: /Get secure download/i })).toHaveLength(1);

    fireEvent.click(screen.getByRole("button", { name: /Get secure download/i }));
    await waitFor(() => expect(client.downloadEvidence).toHaveBeenCalledTimes(1));
    await waitFor(() => expect(openSpy).toHaveBeenCalledTimes(1));
    openSpy.mockRestore();
  });

  it("requires confirmation dialog for DPDP DELETE erasure explaining statutory retention", async () => {
    const client = makePrivacyClient();
    render(
      <PrivacyRequestsView
        initialPage={{ items: [], hasMore: false }}
        clientFactory={() => client}
      />,
    );

    fireEvent.change(screen.getByLabelText(/Request type/i), { target: { value: "DELETE" } });
    fireEvent.click(screen.getByRole("button", { name: /Request account erasure/i }));
    expect(screen.getByRole("dialog")).toBeVisible();
    expect(screen.getByText(/statutory GST invoices/i)).toBeVisible();
    expect(client.submitPrivacyRequest).not.toHaveBeenCalled();

    fireEvent.click(screen.getByRole("button", { name: /Submit erasure request/i }));
    expect(await screen.findByText(/Privacy request submitted/i)).toBeVisible();
    expect(client.submitPrivacyRequest).toHaveBeenCalledWith(
      expect.objectContaining({
        type: "DELETE",
        operationKey: expect.stringMatching(/^cos-privacy-delete-/),
      }),
      "csrf-priv-1",
    );
  });
});
