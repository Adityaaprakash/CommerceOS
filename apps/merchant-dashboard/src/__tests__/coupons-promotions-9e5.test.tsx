import { afterEach, describe, expect, it, vi } from "vitest";
import { cleanup, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { MemoryRouter } from "react-router";
import type {
  CouponPageResponse,
  CouponResponse,
  MerchantWorkspaceSummary,
} from "@commerceos/api-client";
import { AppProviders } from "../app/providers/AppProviders";
import { AppRouter } from "../app/routing/AppRouter";
import {
  formatBpsAsPercent,
  formatCouponBenefit,
  getCouponScheduleBadge,
  isoUtcToIstDateTimeInput,
  istDateTimeInputToIsoUtc,
  parsePercentToBps,
  validateCouponCodeInput,
  validatePromotionRulesClient,
} from "../features/discounts/coupon-format";
import { MerchantApiError } from "../lib/api/errors";
import { createMerchantQueryClient } from "../lib/query/query-client";
import { createMockMerchantApiClient } from "./auth-test-helpers";

const KITROOM_ID = "11111111-1111-4111-8111-111111111111";
const COUPON_ID = "99999999-9999-4999-8999-999999999951";
const PROD_ID = "77777777-7777-4777-8777-777777777751";

const MANAGER_KITROOM: MerchantWorkspaceSummary = {
  tenantId: KITROOM_ID,
  name: "Kitroom",
  slug: "kitroom",
  systemRole: "MANAGER",
  effectivePermissions: ["COUPON_MANAGE", "CATALOG_READ", "ORDER_VIEW"],
  extraPermissions: [],
  mfaMandatory: false,
};

const FINANCE_KITROOM: MerchantWorkspaceSummary = {
  tenantId: KITROOM_ID,
  name: "Kitroom",
  slug: "kitroom",
  systemRole: "FINANCE",
  effectivePermissions: ["ORDER_VIEW", "FINANCE_EXPORT"],
  extraPermissions: [],
  mfaMandatory: true,
};

const ACTIVE_COUPON: CouponResponse = {
  id: COUPON_ID,
  tenantId: KITROOM_ID,
  normalizedCode: "KIT10",
  name: "10% Seasonal Offer",
  description: "Ten percent off field kits",
  discountType: "PERCENTAGE",
  discountRateBps: 1000,
  maxDiscountPaise: 50000,
  minSubtotalPaise: 100000,
  currency: "INR",
  validFrom: "2026-12-01T00:00:00Z",
  validUntil: "2027-01-31T18:29:00Z",
  usageCap: 100,
  perCustomerCap: 2,
  appliesToAll: true,
  verifiedCustomerRequired: true,
  status: "ACTIVE",
  version: 2,
  rules: [],
  usageSummary: {
    reservedCount: 3,
    redeemedCount: 12,
    overageRedeemedCount: 0,
    remainingOrdinaryCapacity: 85,
  },
  createdAt: "2026-12-01T00:00:00Z",
  updatedAt: "2026-12-10T00:00:00Z",
};

const ARCHIVED_COUPON: CouponResponse = {
  ...ACTIVE_COUPON,
  id: "99999999-9999-4999-8999-999999999952",
  normalizedCode: "OLD50",
  name: "Archived Promo",
  status: "ARCHIVED",
  version: 4,
};

function renderRoute(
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

describe("coupon-format helpers (Phase 9E.5)", () => {
  it("validates coupon codes, exact bps conversion, IST/UTC schedule conversion, and scope rules", () => {
    expect(validateCouponCodeInput("save200")).toEqual({ ok: true, code: "SAVE200" });
    expect(validateCouponCodeInput("ab").ok).toBe(false);
    expect(validateCouponCodeInput("-BAD").ok).toBe(false);

    expect(parsePercentToBps("12.5")).toEqual({ ok: true, bps: 1250 });
    expect(parsePercentToBps("0").ok).toBe(false);
    expect(parsePercentToBps("100.01").ok).toBe(false);
    expect(formatBpsAsPercent(1250)).toBe("12.5%");
    expect(formatCouponBenefit(ACTIVE_COUPON)).toBe("10% off (max ₹500.00)");

    const ist = isoUtcToIstDateTimeInput("2026-12-26T00:00:00Z");
    expect(ist).toBe("2026-12-26T05:30");
    expect(istDateTimeInputToIsoUtc("2026-12-26T05:30")).toEqual({
      ok: true,
      iso: "2026-12-26T00:00:00.000Z",
    });

    expect(
      getCouponScheduleBadge(
        { status: "ACTIVE", validFrom: "2026-01-01T00:00:00Z", validUntil: "2026-01-02T00:00:00Z" },
        Date.parse("2026-02-01T00:00:00Z"),
      ),
    ).toEqual({ label: "Expired", tone: "danger" });

    expect(validatePromotionRulesClient(false, []).ok).toBe(false);
    expect(
      validatePromotionRulesClient(true, [
        { ruleType: "INCLUDE_PRODUCT", productId: PROD_ID },
        { ruleType: "EXCLUDE_PRODUCT", productId: PROD_ID },
      ]).ok,
    ).toBe(false);
    expect(
      validatePromotionRulesClient(false, [{ ruleType: "INCLUDE_PRODUCT", productId: PROD_ID }]).ok,
    ).toBe(true);
  });
});

describe("DiscountsPage & CouponDetailPage (Phase 9E.5)", () => {
  it("lists coupons with reserved/redeemed counters, creates fixed coupon, and blocks duplicate/invalid codes", async () => {
    let createdPayload: unknown = null;
    const pageResp: CouponPageResponse = {
      items: [ACTIVE_COUPON, ARCHIVED_COUPON],
      hasMore: false,
    };

    const apiClient = createMockMerchantApiClient({
      getSession: vi.fn().mockResolvedValue({
        authenticated: true,
        audience: "MERCHANT",
        authState: "AUTHENTICATED",
        userId: "u-mgr",
        displayName: "Ops Manager",
        emailMasked: "m***@kitroom.example",
        emailVerified: true,
        mfaEnabled: true,
        csrfToken: "csrf-1",
      }),
      listAuthorizedWorkspaces: vi.fn().mockResolvedValue({ workspaces: [MANAGER_KITROOM] }),
      request: vi
        .fn()
        .mockImplementation(async (path: string, opts?: { method?: string; body?: unknown }) => {
          if (path.startsWith("/merchant/coupons") && opts?.method === "GET") return pageResp;
          if (path === "/merchant/coupons" && opts?.method === "POST") {
            createdPayload = opts.body;
            return {
              ...ACTIVE_COUPON,
              id: "99999999-9999-4999-8999-999999999953",
              normalizedCode: "SAVE200",
              discountType: "FIXED",
              discountAmountPaise: 20000,
              status: "DRAFT",
              version: 1,
            };
          }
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

    renderRoute(apiClient, "/discounts");

    await screen.findByText("KIT10", undefined, { timeout: 5000 });
    expect(screen.getAllByText(/Redeemed 12 · Reserved 3/i).length).toBeGreaterThanOrEqual(1);
    expect(screen.getAllByText(/85 left/i).length).toBeGreaterThanOrEqual(1);
    expect(screen.getByText("OLD50")).toBeTruthy();

    fireEvent.click(screen.getByRole("button", { name: "Create coupon" }));
    const dialog = await screen.findByRole("dialog", { name: "Create coupon" });

    // Invalid code rejected cleanly
    fireEvent.change(within(dialog).getByLabelText(/Coupon code/i), { target: { value: "a" } });
    fireEvent.change(within(dialog).getByLabelText(/Display name/i), {
      target: { value: "Welcome ₹200" },
    });
    fireEvent.change(within(dialog).getByLabelText(/Fixed discount amount/i), {
      target: { value: "200.00" },
    });
    fireEvent.click(within(dialog).getByRole("button", { name: "Create coupon" }));
    await within(dialog).findByText(/3–32 characters/i);

    fireEvent.change(within(dialog).getByLabelText(/Coupon code/i), {
      target: { value: "save200" },
    });
    fireEvent.click(within(dialog).getByRole("button", { name: "Create coupon" }));

    await waitFor(() => {
      expect(createdPayload).toMatchObject({
        code: "SAVE200",
        name: "Welcome ₹200",
        discountType: "FIXED",
        discountAmountPaise: 20000,
        currency: "INR",
      });
    });
  });

  it("handles If-Match PATCH and 412 conflict recovery on CouponDetailPage", async () => {
    let patchVersion: number | undefined;
    let patchBody: Record<string, unknown> | undefined;
    let shouldFail412 = true;

    const apiClient = createMockMerchantApiClient({
      getSession: vi.fn().mockResolvedValue({
        authenticated: true,
        audience: "MERCHANT",
        authState: "AUTHENTICATED",
        userId: "u-mgr",
        displayName: "Ops Manager",
        emailMasked: "m***@kitroom.example",
        emailVerified: true,
        mfaEnabled: true,
        csrfToken: "csrf-1",
      }),
      listAuthorizedWorkspaces: vi.fn().mockResolvedValue({ workspaces: [MANAGER_KITROOM] }),
      request: vi
        .fn()
        .mockImplementation(
          async (
            path: string,
            opts?: { method?: string; ifMatchVersion?: number; body?: Record<string, unknown> },
          ) => {
            if (path === `/merchant/coupons/${COUPON_ID}` && opts?.method === "GET") {
              return ACTIVE_COUPON;
            }
            if (path === `/merchant/coupons/${COUPON_ID}` && opts?.method === "PATCH") {
              patchVersion = opts.ifMatchVersion;
              patchBody = opts.body;
              if (shouldFail412) {
                shouldFail412 = false;
                throw new MerchantApiError({
                  kind: "PRECONDITION_FAILED",
                  status: 412,
                  code: "PRECONDITION_FAILED",
                  title: "Conflict",
                  detail: "ETag mismatch",
                  violations: [],
                });
              }
              return { ...ACTIVE_COUPON, version: 3, name: "Updated Offer" };
            }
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

    renderRoute(apiClient, `/discounts/${COUPON_ID}`);

    await screen.findByRole("heading", { level: 1, name: "KIT10" });
    fireEvent.click(screen.getByRole("button", { name: "Edit coupon" }));
    const dialog = await screen.findByRole("dialog", { name: /Edit coupon KIT10/i });
    expect((within(dialog).getByLabelText(/Coupon code/i) as HTMLInputElement).disabled).toBe(true);
    fireEvent.change(within(dialog).getByLabelText(/Display name/i), {
      target: { value: "Updated Offer" },
    });
    fireEvent.click(within(dialog).getByRole("button", { name: "Save changes" }));

    await within(dialog).findByText(/Coupon modified concurrently/i);
    expect(patchVersion).toBe(2);
    expect(patchBody?.code).toBeUndefined();
    expect((within(dialog).getByLabelText(/Display name/i) as HTMLInputElement).value).toBe(
      "Updated Offer",
    );
  });

  it("blocks FINANCE without COUPON_MANAGE from accessing /discounts", async () => {
    const requestedPaths: string[] = [];
    const apiClient = createMockMerchantApiClient({
      getSession: vi.fn().mockResolvedValue({
        authenticated: true,
        audience: "MERCHANT",
        authState: "AUTHENTICATED",
        userId: "u-fin",
        displayName: "Finance Ops",
        emailMasked: "f***@kitroom.example",
        emailVerified: true,
        mfaEnabled: true,
        csrfToken: "csrf-1",
      }),
      listAuthorizedWorkspaces: vi.fn().mockResolvedValue({ workspaces: [FINANCE_KITROOM] }),
      request: vi.fn().mockImplementation(async (path: string) => {
        requestedPaths.push(path);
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

    renderRoute(apiClient, "/discounts");
    await screen.findByText("Permission required");
    expect(requestedPaths.some((p) => p.includes("/coupons"))).toBe(false);
  });
});
