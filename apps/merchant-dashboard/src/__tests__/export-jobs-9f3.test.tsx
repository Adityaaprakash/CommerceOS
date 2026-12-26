import { QueryClient } from "@tanstack/react-query";
import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { MemoryRouter } from "react-router";
import { describe, expect, it, vi } from "vitest";
import type {
  MerchantExportJobResponse,
  MerchantExportPageResponse,
  MerchantWorkspaceSummary,
} from "@commerceos/api-client";
import { AppProviders } from "../app/providers/AppProviders";
import { AppRouter } from "../app/routing/AppRouter";
import { MerchantApiError } from "../lib/api/errors";
import { createMockMerchantApiClient } from "./auth-test-helpers";
import {
  formatExportBytes,
  getExportStatusMeta,
  hasNonTerminalExportJobs,
} from "../features/exports/exports-format";

const FINANCE_KITROOM: MerchantWorkspaceSummary = {
  tenantId: "tenant-kitroom",
  slug: "kitroom",
  name: "Kitroom",
  systemRole: "FINANCE",
  effectivePermissions: ["ORDER_VIEW", "FINANCE_EXPORT", "REFUND_INITIATE"],
  extraPermissions: [],
  mfaMandatory: false,
};

const CATALOG_KITROOM: MerchantWorkspaceSummary = {
  tenantId: "tenant-kitroom",
  slug: "kitroom",
  name: "Kitroom",
  systemRole: "CATALOG",
  effectivePermissions: ["CATALOG_READ"],
  extraPermissions: [],
  mfaMandatory: false,
};

function makeJob(overrides?: Partial<MerchantExportJobResponse>): MerchantExportJobResponse {
  return {
    id: "11111111-1111-4111-8111-111111111111",
    tenantId: "tenant-kitroom",
    requesterId: "u-fin",
    type: "SALES",
    status: "READY",
    filters: { startDate: "2026-12-01", endDate: "2026-12-26", timezone: "Asia/Kolkata" },
    attemptCount: 1,
    snapshotAt: "2026-12-26T08:00:00Z",
    artifactAvailable: true,
    fileName: "sales-2026-12.csv",
    contentType: "text/csv; charset=utf-8",
    rowCount: 12,
    fileSizeBytes: 4096,
    checksumSha256: "abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789",
    expiresAt: "2026-12-27T08:00:00Z",
    requestedAt: "2026-12-26T07:59:00Z",
    completedAt: "2026-12-26T08:00:00Z",
    updatedAt: "2026-12-26T08:00:00Z",
    ...overrides,
  };
}

function renderExports(apiClient: ReturnType<typeof createMockMerchantApiClient>) {
  const queryClient = new QueryClient({
    defaultOptions: { queries: { retry: false }, mutations: { retry: false } },
  });
  return render(
    <MemoryRouter initialEntries={["/exports"]}>
      <AppProviders queryClient={queryClient} apiClient={apiClient}>
        <AppRouter />
      </AppProviders>
    </MemoryRouter>,
  );
}

describe("exports-format helpers (Phase 9F.3)", () => {
  it("distinguishes non-terminal polling states from terminal states and formats bytes", () => {
    expect(hasNonTerminalExportJobs([makeJob({ status: "READY" })])).toBe(false);
    expect(hasNonTerminalExportJobs([makeJob({ status: "FAILED" })])).toBe(false);
    expect(hasNonTerminalExportJobs([makeJob({ status: "EXPIRED" })])).toBe(false);
    expect(hasNonTerminalExportJobs([makeJob({ status: "PENDING" })])).toBe(true);
    expect(hasNonTerminalExportJobs([makeJob({ status: "PROCESSING" })])).toBe(true);
    expect(hasNonTerminalExportJobs([makeJob({ status: "RETRY_PENDING" })])).toBe(true);
    expect(getExportStatusMeta("RETRY_PENDING").label).toBe("Retry pending");
    expect(formatExportBytes(2048)).toBe("2.0 KiB");
  });
});

describe("ExportsPage & ExportRequestDialog (Phase 9F.3)", () => {
  it("queues SALES/INVENTORY payloads cleanly, triggers MFA_STEP_UP_REQUIRED replay preserving Idempotency-Key, and polls pending states", async () => {
    const idempotencyKeys: string[] = [];
    const postBodies: Record<string, unknown>[] = [];
    let firstPost = true;
    const jobs: MerchantExportJobResponse[] = [
      makeJob({ id: "job-ready-1", status: "READY" }),
      makeJob({
        id: "job-retry-2",
        type: "INVENTORY",
        status: "RETRY_PENDING",
        filters: { timezone: "UTC", lowStockOnly: true },
        safeError: "Transient storage hiccup",
      }),
    ];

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
      stepUpMfa: vi.fn().mockResolvedValue({
        mfaVerifiedAt: "2026-12-26T09:00:00Z",
        stepUpExpiresAt: "2026-12-26T09:10:00Z",
      }),
      request: vi.fn().mockImplementation(
        async (
          path: string,
          opts?: {
            method?: string;
            body?: Record<string, unknown>;
            headers?: Record<string, string>;
            idempotencyKey?: string;
          },
        ) => {
          if (path.startsWith("/merchant/exports") && (!opts?.method || opts.method === "GET")) {
            const page: MerchantExportPageResponse = {
              items: jobs,
              hasMore: false,
              nextCursor: undefined,
            };
            return page;
          }
          if (path === "/merchant/exports" && opts?.method === "POST") {
            const key = opts.idempotencyKey ?? opts.headers?.["Idempotency-Key"] ?? "";
            idempotencyKeys.push(key);
            if (opts.body) postBodies.push(opts.body);
            if (firstPost) {
              firstPost = false;
              throw new MerchantApiError({
                kind: "FORBIDDEN",
                status: 403,
                code: "MFA_STEP_UP_REQUIRED",
                title: "Step-up MFA required",
                detail: "Verify TOTP to queue export",
                violations: [],
              });
            }
            return makeJob({ id: "job-created-3", type: "INVENTORY", status: "PENDING" });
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

    renderExports(apiClient);

    await screen.findByText(/Auto-refresh active/i, undefined, { timeout: 5000 });
    expect(screen.getAllByText("Ready").length).toBeGreaterThanOrEqual(1);
    expect(screen.getAllByText("Retry pending").length).toBeGreaterThanOrEqual(1);

    fireEvent.click(screen.getByRole("button", { name: "New export" }));
    const dialog = await screen.findByRole("dialog", { name: "Request CSV export" });

    // Switch to INVENTORY -> date inputs disappear and low-stock option appears
    fireEvent.change(within(dialog).getByLabelText(/Export category/i), {
      target: { value: "INVENTORY" },
    });
    expect(within(dialog).queryByLabelText("Start date")).toBeNull();
    fireEvent.click(within(dialog).getByLabelText(/Low-stock SKUs only/i));
    fireEvent.click(within(dialog).getByRole("button", { name: "Queue export" }));

    // Step-up MFA dialog opens reactively on 403 MFA_STEP_UP_REQUIRED
    const mfaDialog = await screen.findByRole("dialog", { name: /Verify your identity/i });
    fireEvent.change(within(mfaDialog).getByLabelText(/6-digit authenticator code/i), {
      target: { value: "123456" },
    });
    fireEvent.click(within(mfaDialog).getByRole("button", { name: /Verify & continue/i }));

    await waitFor(() => {
      expect(idempotencyKeys.length).toBe(2);
    });
    expect(idempotencyKeys[0]).toBeTruthy();
    expect(idempotencyKeys[0]).toBe(idempotencyKeys[1]);
    expect(postBodies[1]).toEqual({
      type: "INVENTORY",
      timezone: "Asia/Kolkata",
      lowStockOnly: true,
    });
  });

  it("blocks CATALOG without FINANCE_EXPORT from accessing /exports", async () => {
    const requestedPaths: string[] = [];
    const apiClient = createMockMerchantApiClient({
      getSession: vi.fn().mockResolvedValue({
        authenticated: true,
        audience: "MERCHANT",
        authState: "AUTHENTICATED",
        userId: "u-cat",
        displayName: "Catalog User",
        emailMasked: "c***@kitroom.example",
        emailVerified: true,
        mfaEnabled: true,
        csrfToken: "csrf-1",
      }),
      listAuthorizedWorkspaces: vi.fn().mockResolvedValue({ workspaces: [CATALOG_KITROOM] }),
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

    renderExports(apiClient);
    await screen.findByText("Permission required");
    expect(requestedPaths.some((p) => p.includes("/exports"))).toBe(false);
  });
});
