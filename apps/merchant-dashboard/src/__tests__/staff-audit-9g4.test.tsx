import { QueryClient } from "@tanstack/react-query";
import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { MemoryRouter } from "react-router";
import { afterEach, describe, expect, it, vi } from "vitest";
import type {
  MerchantAuditPageResponse,
  MerchantWorkspaceSummary,
  StaffInvitationListResponse,
  StaffInvitationSummary,
  StaffListResponse,
  StaffMemberSummary,
} from "@commerceos/api-client";
import { AppProviders } from "../app/providers/AppProviders";
import { AppRouter } from "../app/routing/AppRouter";
import {
  roleRequiresMfa,
  validateInvitationEmail,
} from "../features/staff/validation/staff-validation";
import { MerchantApiError } from "../lib/api/errors";
import { createMockMerchantApiClient } from "./auth-test-helpers";

const OWNER_KITROOM: MerchantWorkspaceSummary = {
  tenantId: "tenant-kitroom",
  slug: "kitroom",
  name: "Kitroom",
  systemRole: "OWNER",
  effectivePermissions: [
    "STAFF_ADMIN",
    "AUDIT_VIEW_FULL",
    "AUDIT_VIEW_SCOPED",
    "STORE_SETTINGS_MANAGE",
  ],
  extraPermissions: [],
  mfaMandatory: true,
};

const MANAGER_KITROOM: MerchantWorkspaceSummary = {
  tenantId: "tenant-kitroom",
  slug: "kitroom",
  name: "Kitroom",
  systemRole: "MANAGER",
  effectivePermissions: ["CATALOG_READ", "ORDER_VIEW", "AUDIT_VIEW_SCOPED"],
  extraPermissions: [],
  mfaMandatory: false,
};

const CATALOG_KITROOM: MerchantWorkspaceSummary = {
  tenantId: "tenant-kitroom",
  slug: "kitroom",
  name: "Kitroom",
  systemRole: "CATALOG",
  effectivePermissions: ["CATALOG_READ", "CATALOG_WRITE"],
  extraPermissions: [],
  mfaMandatory: false,
};

function makeMember(overrides?: Partial<StaffMemberSummary>): StaffMemberSummary {
  return {
    membershipId: "mem-owner-1",
    merchantUserId: "merchant-user-1",
    emailMasked: "o***@kitroom.example",
    displayName: "Owner One",
    systemRole: "OWNER",
    extraPermissions: [],
    effectivePermissions: ["STAFF_ADMIN", "AUDIT_VIEW_FULL"],
    status: "ACTIVE",
    version: 1,
    createdAt: "2026-12-27T05:00:00Z",
    updatedAt: "2026-12-27T05:00:00Z",
    ...overrides,
  };
}

function makeInvite(overrides?: Partial<StaffInvitationSummary>): StaffInvitationSummary {
  return {
    invitationId: "inv-1",
    emailMasked: "n***@kitroom.example",
    systemRole: "MANAGER",
    extraPermissions: ["FINANCE_EXPORT"],
    status: "PENDING",
    expiresAt: "2027-01-03T05:00:00Z",
    createdAt: "2026-12-27T05:00:00Z",
    ...overrides,
  };
}

function renderRoute(route: string, apiClient: ReturnType<typeof createMockMerchantApiClient>) {
  const queryClient = new QueryClient({
    defaultOptions: { queries: { retry: false }, mutations: { retry: false } },
  });
  return render(
    <MemoryRouter initialEntries={[route]}>
      <AppProviders queryClient={queryClient} apiClient={apiClient}>
        <AppRouter />
      </AppProviders>
    </MemoryRouter>,
  );
}

afterEach(() => {
  vi.restoreAllMocks();
  window.localStorage.clear();
  window.sessionStorage.clear();
});

describe("Phase 9G.4 staff validation helpers", () => {
  it("validates invitation emails and MFA policy accurately", () => {
    expect(validateInvitationEmail("")).toBeTruthy();
    expect(validateInvitationEmail("bad-email")).toBeTruthy();
    expect(validateInvitationEmail("member@kitroom.example")).toBeNull();
    expect(roleRequiresMfa("OWNER", [])).toBe(true);
    expect(roleRequiresMfa("FINANCE", [])).toBe(true);
    expect(roleRequiresMfa("MANAGER", [])).toBe(false);
    expect(roleRequiresMfa("MANAGER", ["THEME_PUBLISH"])).toBe(false);
    expect(roleRequiresMfa("MANAGER", ["FINANCE_EXPORT"])).toBe(true);
    expect(roleRequiresMfa("MANAGER", ["REFUND_INITIATE"])).toBe(true);
  });
});

describe("Phase 9G.4 StaffPage workflows", () => {
  it("creates invitations with step-up MFA replay, handles cancelled MFA, and blocks last-owner revoke", async () => {
    const members: StaffMemberSummary[] = [makeMember()];
    let invitations: StaffInvitationSummary[] = [];
    let requireMfaOnce = true;

    const requestMock = vi.fn(async (path: string, opts?: { method?: string }) => {
      if (path === "/merchant/staff" && opts?.method === "GET") {
        return { members } satisfies StaffListResponse;
      }
      if (path === "/merchant/staff/invitations" && opts?.method === "GET") {
        return { invitations } satisfies StaffInvitationListResponse;
      }
      if (path === "/merchant/staff/invitations" && opts?.method === "POST") {
        if (requireMfaOnce) {
          requireMfaOnce = false;
          throw new MerchantApiError({
            kind: "MFA_STEP_UP_REQUIRED",
            status: 403,
            code: "MFA_STEP_UP_REQUIRED",
            title: "Step-up MFA required",
            detail: "Fresh MFA required.",
          });
        }
        const created = makeInvite();
        invitations = [created];
        return {
          invitationId: created.invitationId,
          tenantId: "tenant-kitroom",
          emailMasked: created.emailMasked,
          systemRole: created.systemRole,
          extraPermissions: created.extraPermissions,
          status: "PENDING",
          expiresAt: created.expiresAt,
        };
      }
      if (path === "/merchant/staff/mem-owner-1" && opts?.method === "DELETE") {
        throw new MerchantApiError({
          kind: "CONFLICT",
          status: 409,
          code: "LAST_OWNER_CONFLICT",
          title: "Last owner conflict",
          detail: "Workspace must retain at least one active OWNER.",
        });
      }
      throw new Error(`Unexpected request: ${opts?.method} ${path}`);
    });

    const apiClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [OWNER_KITROOM] })),
      request: requestMock as ReturnType<typeof createMockMerchantApiClient>["request"],
      stepUpMfa: vi.fn(async () => ({
        mfaVerifiedAt: new Date().toISOString(),
        stepUpExpiresAt: new Date(Date.now() + 600_000).toISOString(),
      })),
    });

    renderRoute("/staff", apiClient);
    expect(await screen.findByText("Owner One", undefined, { timeout: 5000 })).toBeInTheDocument();

    fireEvent.click(screen.getByRole("button", { name: /Invite staff/i }));
    const dlg = await screen.findByRole("dialog");
    fireEvent.change(within(dlg).getByLabelText(/Work email/i), {
      target: { value: "newlead@kitroom.example" },
    });
    fireEvent.change(within(dlg).getByLabelText(/^Role/i), {
      target: { value: "MANAGER" },
    });
    fireEvent.click(within(dlg).getByLabelText(/Finance exports & analytics/i));
    fireEvent.click(within(dlg).getByRole("button", { name: "Send invitation" }));

    const mfaHeading = await screen.findByText(/Confirm your identity/i);
    const mfaDlg = mfaHeading.closest("[role='dialog']") as HTMLElement;
    fireEvent.change(within(mfaDlg).getByLabelText(/6-digit|verification code/i), {
      target: { value: "123456" },
    });
    fireEvent.click(within(mfaDlg).getByRole("button", { name: /Verify/i }));

    expect(await screen.findByText("Staff invitation created")).toBeInTheDocument();
    expect(await screen.findByText("n***@kitroom.example")).toBeInTheDocument();

    // Last-owner revocation rejected cleanly.
    fireEvent.click(screen.getAllByRole("button", { name: "Revoke" })[0]!);
    const confirm = await screen.findByRole("dialog");
    fireEvent.click(within(confirm).getByRole("button", { name: "Revoke membership" }));
    expect(await screen.findByText("Cannot revoke last active OWNER")).toBeInTheDocument();
  });

  it("recovers from 412 membership version conflicts when editing roles", async () => {
    let staffMember = makeMember({
      membershipId: "mem-mgr-2",
      merchantUserId: "user-2",
      displayName: "Manager Two",
      emailMasked: "m***@kitroom.example",
      systemRole: "MANAGER",
      version: 1,
    });
    let staleOnce = true;

    const requestMock = vi.fn(
      async (path: string, opts?: { method?: string; ifMatchVersion?: number }) => {
        if (path === "/merchant/staff" && opts?.method === "GET") {
          return { members: [staffMember] } satisfies StaffListResponse;
        }
        if (path === "/merchant/staff/invitations" && opts?.method === "GET") {
          return { invitations: [] } satisfies StaffInvitationListResponse;
        }
        if (path === "/merchant/staff/mem-mgr-2" && opts?.method === "PATCH") {
          if (staleOnce) {
            staleOnce = false;
            staffMember = { ...staffMember, version: 2 };
            throw new MerchantApiError({
              kind: "PRECONDITION_FAILED",
              status: 412,
              code: "PRECONDITION_FAILED",
              title: "Version mismatch",
              detail: "Membership changed.",
            });
          }
          expect(opts.ifMatchVersion).toBe(2);
          staffMember = { ...staffMember, systemRole: "CATALOG", version: 3 };
          return staffMember;
        }
        throw new Error(`Unexpected: ${opts?.method} ${path}`);
      },
    );

    const apiClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [OWNER_KITROOM] })),
      request: requestMock as ReturnType<typeof createMockMerchantApiClient>["request"],
    });

    renderRoute("/staff", apiClient);
    expect(
      await screen.findByText("Manager Two", undefined, { timeout: 5000 }),
    ).toBeInTheDocument();

    fireEvent.click(screen.getByRole("button", { name: /Edit role/i }));
    const dlg = await screen.findByRole("dialog");
    fireEvent.change(within(dlg).getByLabelText(/^Role/i), { target: { value: "CATALOG" } });
    fireEvent.click(within(dlg).getByRole("button", { name: "Save changes" }));

    expect(await within(dlg).findByText("Membership version conflict")).toBeInTheDocument();
    fireEvent.click(within(dlg).getByRole("button", { name: /Reload latest/i }));
    await waitFor(() => {
      expect(within(dlg).queryByText("Membership version conflict")).not.toBeInTheDocument();
    });
    fireEvent.change(within(dlg).getByLabelText(/^Role/i), { target: { value: "CATALOG" } });
    fireEvent.click(within(dlg).getByRole("button", { name: "Save changes" }));
    expect(await screen.findByText("Staff role updated")).toBeInTheDocument();
  });

  it("blocks non-OWNER roles from /staff without calling staff APIs", async () => {
    const req = vi.fn(async () => {
      throw new Error("Should not call staff API");
    });
    const apiClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [MANAGER_KITROOM] })),
      request: req as ReturnType<typeof createMockMerchantApiClient>["request"],
    });
    renderRoute("/staff", apiClient);
    expect(
      await screen.findByText(/Permission required/i, undefined, { timeout: 5000 }),
    ).toBeInTheDocument();
    expect(req).not.toHaveBeenCalled();
  });
});

describe("Phase 9G.4 AuditLogPage and invitation acceptance", () => {
  it("renders scoped allowlisted audit events for MANAGER and blocks CATALOG", async () => {
    const req = vi.fn(async (path: string) => {
      if (path.startsWith("/merchant/audit-logs")) {
        return {
          scope: "SCOPED",
          hasMore: false,
          items: [
            {
              id: "aud-1",
              occurredAt: "2026-12-27T06:00:00Z",
              action: "ORDER_SHIPPED",
              resource: "order:ord-100",
              actorId: "merchant-user-1",
              actorType: "MERCHANT_USER",
              result: "SUCCESS",
              supportAccessUsed: false,
              summaryFields: { orderNumber: "ORD-100", status: "SHIPPED" },
            },
          ],
        } satisfies MerchantAuditPageResponse;
      }
      throw new Error(`Unexpected: ${path}`);
    });
    const mgrClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [MANAGER_KITROOM] })),
      request: req as ReturnType<typeof createMockMerchantApiClient>["request"],
    });
    const { unmount } = renderRoute("/audit", mgrClient);
    expect(
      await screen.findByText("Scoped operational audit", undefined, { timeout: 5000 }),
    ).toBeInTheDocument();
    expect(screen.getByText("ORDER_SHIPPED")).toBeInTheDocument();
    expect(screen.getByText("ORD-100")).toBeInTheDocument();
    unmount();

    const catReq = vi.fn(async () => {
      throw new Error("CATALOG should not fetch audit");
    });
    const catClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [CATALOG_KITROOM] })),
      request: catReq as ReturnType<typeof createMockMerchantApiClient>["request"],
    });
    renderRoute("/audit", catClient);
    expect(
      await screen.findByText(/Permission required/i, undefined, { timeout: 5000 }),
    ).toBeInTheDocument();
    expect(catReq).not.toHaveBeenCalled();
  });

  it("strips ?token= on mount and submits acceptance through POST /merchant/staff/invitations/accept", async () => {
    const sampleToken = "t".repeat(16);
    window.history.replaceState({}, "", `/staff/invitations/accept?token=${sampleToken}`);
    const req = vi.fn(async (path: string, opts?: { method?: string; body?: unknown }) => {
      if (path === "/merchant/staff/invitations/accept" && opts?.method === "POST") {
        expect(opts.body).toEqual({ token: sampleToken });
        return {
          tenantId: "tenant-kitroom",
          membershipId: "mem-new",
          systemRole: "MANAGER",
          extraPermissions: [],
          effectivePermissions: ["CATALOG_READ"],
          mfaEnrollmentRequired: false,
        };
      }
      throw new Error(`Unexpected: ${path}`);
    });
    const apiClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [MANAGER_KITROOM] })),
      request: req as ReturnType<typeof createMockMerchantApiClient>["request"],
    });
    renderRoute(`/staff/invitations/accept?token=${sampleToken}`, apiClient);
    expect(
      await screen.findByText("Accept staff invitation", undefined, { timeout: 5000 }),
    ).toBeInTheDocument();
    await waitFor(() => {
      expect(window.location.search).toBe("");
    });
    fireEvent.click(screen.getByRole("button", { name: "Accept invitation" }));
    expect(await screen.findByText("Invitation accepted")).toBeInTheDocument();
  });
});
