import { afterEach, describe, expect, it, vi } from "vitest";
import { cleanup, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { MemoryRouter } from "react-router";
import type {
  MerchantCustomerDetailResponse,
  MerchantCustomerPageResponse,
  MerchantOrderPageResponse,
  MerchantWorkspaceSummary,
  PrivacyRequestPageResponse,
} from "@commerceos/api-client";
import { AppProviders } from "../app/providers/AppProviders";
import { AppRouter } from "../app/routing/AppRouter";
import {
  getCustomerStatusMeta,
  getPrivacyStatusMeta,
  getPrivacyTypeMeta,
  validateCustomerSearchQuery,
  validatePrivacyDecisionReason,
} from "../features/customers/customer-format";
import { resolveSafeWorkspaceRoute } from "../features/workspace/workspace-routing";
import { MerchantApiError } from "../lib/api/errors";
import { createMerchantQueryClient } from "../lib/query/query-client";
import { AUTHENTICATED_SESSION_FIXTURE, createMockMerchantApiClient } from "./auth-test-helpers";

const KITROOM_ID = "11111111-1111-4111-8111-111111111111";
const LOOMCRAFT_ID = "22222222-2222-4222-8222-222222222222";
const CUSTOMER_ACTIVE_ID = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa1";
const CUSTOMER_ERASED_ID = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbb2";
const PRIVACY_REQ_ID = "cccccccc-cccc-4ccc-8ccc-ccccccccccc3";

const MANAGER_KITROOM: MerchantWorkspaceSummary = {
  tenantId: KITROOM_ID,
  name: "Kitroom",
  slug: "kitroom",
  systemRole: "MANAGER",
  effectivePermissions: ["CUSTOMER_VIEW", "PRIVACY_MANAGE", "ORDER_VIEW", "ORDER_FULFILMENT_VIEW"],
  extraPermissions: [],
  mfaMandatory: false,
};

const MANAGER_LOOMCRAFT: MerchantWorkspaceSummary = {
  ...MANAGER_KITROOM,
  tenantId: LOOMCRAFT_ID,
  name: "Loomcraft Goods",
  slug: "loomcraft",
};

const FINANCE_ONLY: MerchantWorkspaceSummary = {
  tenantId: KITROOM_ID,
  name: "Kitroom",
  slug: "kitroom",
  systemRole: "FINANCE",
  effectivePermissions: ["ORDER_VIEW", "FINANCE_EXPORT", "REFUND_INITIATE"],
  extraPermissions: [],
  mfaMandatory: true,
};

const ACTIVE_SUMMARY: MerchantCustomerPageResponse["items"] = [
  {
    id: CUSTOMER_ACTIVE_ID,
    displayName: "Asha Rao",
    emailMasked: "a***@commerceos.example",
    phoneMasked: "******3210",
    emailVerified: true,
    marketingConsent: true,
    savedAddressCount: 2,
    status: "ACTIVE",
    version: 3,
    createdAt: "2026-12-20T09:00:00Z",
    updatedAt: "2026-12-24T11:00:00Z",
  },
];

const ACTIVE_DETAIL: MerchantCustomerDetailResponse = {
  id: CUSTOMER_ACTIVE_ID,
  displayName: "Asha Rao",
  normalizedEmail: "asha.rao@commerceos.example",
  phone: "9876543210",
  emailVerified: true,
  marketingConsent: true,
  savedAddressCount: 2,
  status: "ACTIVE",
  version: 3,
  createdAt: "2026-12-20T09:00:00Z",
  updatedAt: "2026-12-24T11:00:00Z",
};

const ERASED_DETAIL: MerchantCustomerDetailResponse = {
  id: CUSTOMER_ERASED_ID,
  displayName: "Deleted Customer",
  normalizedEmail: undefined,
  phone: undefined,
  emailVerified: false,
  marketingConsent: false,
  savedAddressCount: 0,
  status: "ANONYMIZED",
  anonymizedAt: "2026-12-25T10:15:00Z",
  version: 5,
  createdAt: "2026-12-18T08:00:00Z",
  updatedAt: "2026-12-25T10:15:00Z",
};

const CUSTOMER_ORDERS_PAGE: MerchantOrderPageResponse = {
  items: [
    {
      orderId: "ord-kr-asha-1",
      orderNumber: "ORD-2026-0008",
      status: "CONFIRMED",
      paymentMethod: "COD",
      ownershipType: "ACCOUNT",
      customerId: CUSTOMER_ACTIVE_ID,
      historicalCustomerExcluded: false,
      currency: "INR",
      subtotalPaise: 199900,
      discountPaise: 0,
      shippingPaise: 4900,
      shippingDiscountPaise: 0,
      taxablePaise: 173559,
      taxPaise: 31241,
      grandTotalPaise: 204800,
      exceptionFlag: false,
      createdAt: "2026-12-24T12:00:00Z",
      updatedAt: "2026-12-24T12:05:00Z",
    },
  ],
  hasMore: false,
};

function renderCustomers(apiClient = createMockMerchantApiClient(), initialEntry = "/customers") {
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

describe("Phase 9E.1 — merchant customers directory, privacy requests & customer detail", () => {
  afterEach(() => {
    cleanup();
    vi.restoreAllMocks();
    window.localStorage.clear();
    window.sessionStorage.clear();
  });

  it("validates customer search bounds, privacy rejection reasons, badges & workspace switch sanitization", () => {
    expect(validateCustomerSearchQuery("")).toEqual({ ok: true, value: undefined });
    expect(validateCustomerSearchQuery("as").ok).toBe(false);
    expect(validateCustomerSearchQuery("asha\u202e").ok).toBe(false);
    expect(validateCustomerSearchQuery(" 3210 ")).toEqual({ ok: true, value: "3210" });
    expect(validateCustomerSearchQuery("A".repeat(121)).ok).toBe(false);

    expect(validatePrivacyDecisionReason("REJECT", "   ").ok).toBe(false);
    expect(validatePrivacyDecisionReason("COMPLETE", "")).toEqual({ ok: true, value: undefined });
    expect(validatePrivacyDecisionReason("REJECT", "Pending statutory hold")).toEqual({
      ok: true,
      value: "Pending statutory hold",
    });

    expect(getCustomerStatusMeta("ANONYMIZED").label).toBe("Anonymized");
    expect(getPrivacyStatusMeta("VERIFIED").tone).toBe("info");
    expect(getPrivacyTypeMeta("DELETE").tone).toBe("danger");

    expect(resolveSafeWorkspaceRoute(`/customers/${CUSTOMER_ACTIVE_ID}`, "")).toBe("/customers");
  });

  it("renders masked customer list, validates <3 char search without leaking PII, paginates & supports DPDP decision completion", async () => {
    const calls: string[] = [];
    let erased = false;

    const request = vi.fn(async (path: string, opts?: { method?: string; body?: unknown }) => {
      calls.push(`${opts?.method ?? "GET"} ${path}`);
      if (path.startsWith("/merchant/customers?") || path === "/merchant/customers") {
        if (path.includes("cursor=cust-p2")) {
          return {
            items: [
              {
                id: CUSTOMER_ERASED_ID,
                displayName: "Deleted Customer",
                emailVerified: false,
                marketingConsent: false,
                savedAddressCount: 0,
                status: "ANONYMIZED",
                anonymizedAt: "2026-12-25T10:15:00Z",
                version: 5,
                createdAt: "2026-12-18T08:00:00Z",
                updatedAt: "2026-12-25T10:15:00Z",
              },
            ],
            hasMore: false,
          } satisfies MerchantCustomerPageResponse;
        }
        return {
          items: ACTIVE_SUMMARY,
          hasMore: true,
          nextCursor: "cust-p2",
        } satisfies MerchantCustomerPageResponse;
      }
      if (path.startsWith("/merchant/privacy-requests?") || path === "/merchant/privacy-requests") {
        return {
          items: [
            {
              id: PRIVACY_REQ_ID,
              customerId: CUSTOMER_ERASED_ID,
              type: "DELETE",
              status: erased ? "COMPLETED" : "VERIFIED",
              decision: erased ? "FULFILLED" : undefined,
              verificationMethod: "AUTHENTICATED_SESSION",
              createdAt: "2026-12-25T09:00:00Z",
              completedAt: erased ? "2026-12-25T10:15:00Z" : undefined,
              version: erased ? 2 : 1,
            },
          ],
          hasMore: false,
        } satisfies PrivacyRequestPageResponse;
      }
      if (path === `/merchant/privacy-requests/${PRIVACY_REQ_ID}/process`) {
        erased = true;
        return {
          id: PRIVACY_REQ_ID,
          customerId: CUSTOMER_ERASED_ID,
          type: "DELETE",
          status: "COMPLETED",
          decision: "FULFILLED",
          version: 2,
          completedAt: "2026-12-25T10:15:00Z",
        };
      }
      return {};
    });

    const apiClient = createMockMerchantApiClient({
      getSession: vi.fn().mockResolvedValue(AUTHENTICATED_SESSION_FIXTURE),
      listAuthorizedWorkspaces: vi.fn(async () => ({
        workspaces: [MANAGER_KITROOM, MANAGER_LOOMCRAFT],
      })),
      request: request as never,
    });

    renderCustomers(apiClient, "/customers");

    // Multi-workspace user selects Kitroom first
    fireEvent.click(await screen.findByRole("button", { name: /Kitroom/i }, { timeout: 5000 }));

    expect(
      await screen.findByRole("heading", { name: "Customers" }, { timeout: 5000 }),
    ).toBeInTheDocument();
    expect(await screen.findByText("a***@commerceos.example")).toBeInTheDocument();
    expect(screen.getByText("******3210")).toBeInTheDocument();
    expect(screen.queryByText("asha.rao@commerceos.example")).not.toBeInTheDocument();

    // Short search (<3 chars) triggers warning without calling API with invalid 2-char q
    const searchInput = screen.getByPlaceholderText(/Search name \(3\+\)/i);
    fireEvent.change(searchInput, { target: { value: "as" } });
    expect(await screen.findByText(/Search needs at least 3 characters/i)).toBeInTheDocument();
    await new Promise((r) => setTimeout(r, 350));
    expect(calls.some((c) => c.includes("q=as"))).toBe(false);

    // Valid search triggers API cleanly while keeping URL and Web Storage empty of PII
    fireEvent.change(searchInput, { target: { value: "3210" } });
    await waitFor(() => expect(calls.some((c) => c.includes("q=3210"))).toBe(true));
    expect(window.location.search).toBe("");
    expect(window.localStorage.length).toBe(0);
    expect(window.sessionStorage.length).toBe(0);

    fireEvent.click(screen.getByRole("button", { name: "Clear search" }));
    await waitFor(() => expect(screen.getByText("a***@commerceos.example")).toBeInTheDocument());

    // Pagination Next inside Customer directory card -> shows page 2 erased summary
    const directoryCard = screen
      .getByRole("heading", { name: "Customer directory" })
      .closest("section");
    expect(directoryCard).not.toBeNull();
    fireEvent.click(within(directoryCard!).getByRole("button", { name: "Next" }));
    expect(await screen.findByText("Deleted Customer")).toBeInTheDocument();
    expect(screen.getByText("DPDP Erased")).toBeInTheDocument();

    // Complete DELETE privacy request through confirmation dialog
    fireEvent.click(screen.getByRole("button", { name: "Complete erasure" }));
    const dialog = await screen.findByRole("dialog");
    expect(within(dialog).getByText(/Irreversible customer anonymization/i)).toBeInTheDocument();
    fireEvent.click(within(dialog).getByRole("button", { name: "Confirm erasure" }));

    await waitFor(() =>
      expect(
        calls.some((c) => c === `POST /merchant/privacy-requests/${PRIVACY_REQ_ID}/process`),
      ).toBe(true),
    );
  }, 15_000);

  it("renders authorized customer detail + linked order history, honest anonymized detail, and rejects unauthorized roles", async () => {
    const request = vi.fn(async (path: string) => {
      if (path === `/merchant/customers/${CUSTOMER_ACTIVE_ID}`) {
        return ACTIVE_DETAIL;
      }
      if (path.startsWith(`/merchant/orders?customerId=${CUSTOMER_ACTIVE_ID}`)) {
        return CUSTOMER_ORDERS_PAGE;
      }
      if (path === `/merchant/customers/${CUSTOMER_ERASED_ID}`) {
        return ERASED_DETAIL;
      }
      if (path.startsWith(`/merchant/orders?customerId=${CUSTOMER_ERASED_ID}`)) {
        return { items: [], hasMore: false } satisfies MerchantOrderPageResponse;
      }
      throw new MerchantApiError({
        kind: "NOT_FOUND",
        status: 404,
        code: "NOT_FOUND",
        title: "Not found",
        detail: "Customer was not found.",
      });
    });

    const ownerClient = createMockMerchantApiClient({
      getSession: vi.fn().mockResolvedValue(AUTHENTICATED_SESSION_FIXTURE),
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [MANAGER_KITROOM] })),
      request: request as never,
    });

    renderCustomers(ownerClient, `/customers/${CUSTOMER_ACTIVE_ID}`);
    expect(
      await screen.findByRole("heading", { name: "Asha Rao" }, { timeout: 5000 }),
    ).toBeInTheDocument();
    expect(screen.getByText("asha.rao@commerceos.example")).toBeInTheDocument();
    expect(screen.getByText("9876543210")).toBeInTheDocument();
    expect(await screen.findByText("ORD-2026-0008")).toBeInTheDocument();

    cleanup();

    renderCustomers(ownerClient, `/customers/${CUSTOMER_ERASED_ID}`);
    expect(
      await screen.findByRole("heading", { name: "Deleted Customer" }, { timeout: 5000 }),
    ).toBeInTheDocument();
    expect(screen.getByText(/Customer anonymized under DPDP erasure/i)).toBeInTheDocument();
    expect(
      await screen.findByText(/Historical order links removed on erasure/i),
    ).toBeInTheDocument();

    cleanup();

    // FINANCE role lacks CUSTOMER_VIEW -> UI blocks and fires zero /merchant/customers calls
    const financeCalls: string[] = [];
    const financeClient = createMockMerchantApiClient({
      getSession: vi.fn().mockResolvedValue(AUTHENTICATED_SESSION_FIXTURE),
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [FINANCE_ONLY] })),
      request: vi.fn(async (path: string) => {
        financeCalls.push(path);
        return {};
      }) as never,
    });

    renderCustomers(financeClient, "/customers");
    expect(await screen.findByText("Permission required")).toBeInTheDocument();
    expect(financeCalls).toHaveLength(0);
  }, 15_000);
});
