import { QueryClient } from "@tanstack/react-query";
import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { MemoryRouter } from "react-router";
import { afterEach, describe, expect, it, vi } from "vitest";
import type {
  MerchantExportDownloadResponse,
  MerchantExportJobResponse,
  MerchantExportPageResponse,
  MerchantWorkspaceSummary,
} from "@commerceos/api-client";
import { AppProviders } from "../app/providers/AppProviders";
import { AppRouter } from "../app/routing/AppRouter";
import { MerchantApiError } from "../lib/api/errors";
import {
  getSafeExportDownloadHref,
  isExportArtifactDownloadable,
  sanitizeExportDownloadFileName,
} from "../features/exports/exports-format";
import { createMockMerchantApiClient } from "./auth-test-helpers";

const FINANCE_KITROOM: MerchantWorkspaceSummary = {
  tenantId: "tenant-kitroom",
  slug: "kitroom",
  name: "Kitroom",
  systemRole: "FINANCE",
  effectivePermissions: ["ORDER_VIEW", "FINANCE_EXPORT"],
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
    expiresAt: new Date(Date.now() + 3600_000).toISOString(),
    requestedAt: "2026-12-26T07:59:00Z",
    completedAt: "2026-12-26T08:00:00Z",
    updatedAt: "2026-12-26T08:00:00Z",
    ...overrides,
  };
}

function makeDownload(
  overrides?: Partial<MerchantExportDownloadResponse>,
): MerchantExportDownloadResponse {
  return {
    exportId: "11111111-1111-4111-8111-111111111111",
    type: "SALES",
    fileName: "sales-2026-12.csv",
    contentType: "text/csv; charset=utf-8",
    fileSizeBytes: 4096,
    checksumSha256: "abcdef0123456789",
    downloadUrl: "https://exports.commerceos.example/bucket/sales.csv?X-Amz-Signature=sig123",
    downloadUrlExpiresAt: new Date(Date.now() + 300_000).toISOString(),
    artifactExpiresAt: new Date(Date.now() + 3600_000).toISOString(),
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

afterEach(() => {
  vi.restoreAllMocks();
  window.localStorage.clear();
  window.sessionStorage.clear();
});

describe("export download URL safety and availability helpers (Phase 9F.4)", () => {
  it("validates approved storage URLs, rejects credentials and dangerous schemes, and sanitizes filenames", () => {
    expect(
      getSafeExportDownloadHref("https://s3.ap-south-1.amazonaws.com/bucket/a.csv?sig=1", false),
    ).toBe("https://s3.ap-south-1.amazonaws.com/bucket/a.csv?sig=1");
    expect(
      getSafeExportDownloadHref("http://127.0.0.1:9000/exports/a.csv?sig=1", false),
    ).toBeNull();
    expect(getSafeExportDownloadHref("http://127.0.0.1:9000/exports/a.csv?sig=1", true)).toBe(
      "http://127.0.0.1:9000/exports/a.csv?sig=1",
    );
    expect(getSafeExportDownloadHref("http://localhost:9000/exports/a.csv?sig=1", true)).toBe(
      "http://localhost:9000/exports/a.csv?sig=1",
    );
    expect(getSafeExportDownloadHref("http://evil.example/exports/a.csv", true)).toBeNull();
    expect(getSafeExportDownloadHref("https://user:pass@exports.example/a.csv", true)).toBeNull();
    expect(getSafeExportDownloadHref("javascript:alert(1)", true)).toBeNull();
    expect(getSafeExportDownloadHref("data:text/csv,a,b", true)).toBeNull();
    expect(getSafeExportDownloadHref("blob:https://app.example/123", true)).toBeNull();
    expect(getSafeExportDownloadHref("https://exports.example/a.csv\r\ninjected", true)).toBeNull();
    expect(sanitizeExportDownloadFileName('../sales "2026".csv\n')).toBe("..sales 2026.csv");
  });

  it("gates download controls strictly on READY, artifactAvailable, and future expiry", () => {
    const now = Date.parse("2026-12-26T10:00:00Z");
    expect(
      isExportArtifactDownloadable(
        makeJob({ status: "READY", artifactAvailable: true, expiresAt: "2026-12-26T10:01:00Z" }),
        now,
      ),
    ).toBe(true);
    expect(
      isExportArtifactDownloadable(
        makeJob({ status: "READY", artifactAvailable: false, expiresAt: "2026-12-26T10:01:00Z" }),
        now,
      ),
    ).toBe(false);
    expect(
      isExportArtifactDownloadable(
        makeJob({ status: "READY", artifactAvailable: true, expiresAt: "2026-12-26T09:59:59Z" }),
        now,
      ),
    ).toBe(false);
    expect(isExportArtifactDownloadable(makeJob({ status: "EXPIRED" }), now)).toBe(false);
    expect(isExportArtifactDownloadable(makeJob({ status: "PENDING" }), now)).toBe(false);
    expect(isExportArtifactDownloadable(makeJob({ status: "FAILED" }), now)).toBe(false);
  });
});

describe("ExportsPage & ExportJobDetailDialog secure downloads (Phase 9F.4)", () => {
  it("enforces step-up MFA on download, aborts on cancel, initiates ephemeral anchor on TOTP success without Web Storage persistence", async () => {
    const clickedLinks: Array<{
      href: string | null;
      rel: string | null;
      referrerPolicy: string | null;
      download: string | null;
    }> = [];
    vi.spyOn(HTMLAnchorElement.prototype, "click").mockImplementation(function (
      this: HTMLAnchorElement,
    ) {
      clickedLinks.push({
        href: this.getAttribute("href"),
        rel: this.getAttribute("rel"),
        referrerPolicy: this.getAttribute("referrerpolicy"),
        download: this.getAttribute("download"),
      });
    });

    const jobA = makeJob({ id: "aaaaaaaa-1111-4111-8111-111111111111", fileName: "sales-a.csv" });
    const jobB = makeJob({
      id: "bbbbbbbb-2222-4222-8222-222222222222",
      type: "TAX",
      fileName: "tax-b.csv",
    });
    const jobExpired = makeJob({
      id: "cccccccc-3333-4333-8333-333333333333",
      status: "EXPIRED",
      artifactAvailable: false,
    });
    const jobCleaned = makeJob({
      id: "dddddddd-4444-4444-8444-444444444444",
      status: "READY",
      artifactAvailable: false,
    });

    let downloadCalls = 0;
    let firstDownloadThrowsMfa = true;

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
        mfaVerifiedAt: new Date().toISOString(),
        stepUpExpiresAt: new Date(Date.now() + 600_000).toISOString(),
      }),
      request: vi.fn().mockImplementation(async (path: string) => {
        if (path.startsWith("/merchant/exports") && path.endsWith("/download")) {
          downloadCalls += 1;
          if (firstDownloadThrowsMfa) {
            firstDownloadThrowsMfa = false;
            throw new MerchantApiError({
              kind: "FORBIDDEN",
              status: 403,
              code: "MFA_STEP_UP_REQUIRED",
              title: "MFA required",
              detail: "Fresh TOTP required to download CSV",
              violations: [],
            });
          }
          return makeDownload({ fileName: "sales-a.csv" });
        }
        if (path.startsWith("/merchant/exports/")) {
          return jobA;
        }
        const page: MerchantExportPageResponse = {
          items: [jobA, jobB, jobExpired, jobCleaned],
          hasMore: false,
          nextCursor: undefined,
        };
        return page;
      }),
    });

    renderExports(apiClient);
    const downloadBtns = await screen.findAllByRole(
      "button",
      { name: /^Download CSV/i },
      { timeout: 5000 },
    );
    expect(downloadBtns.length).toBe(2); // Expired & cleaned READY jobs render NO Download button!
    expect(downloadCalls).toBe(0); // Never prefetches signed URLs!

    // Click Download on job A -> MFA opens -> Cancel -> zero anchor clicks!
    fireEvent.click(downloadBtns[0]!);
    const mfa1 = await screen.findByRole("dialog", { name: /Verify your identity/i });
    fireEvent.click(within(mfa1).getByRole("button", { name: /^Cancel$/ }));
    await screen.findByText(/Identity verification cancelled/i);
    expect(clickedLinks.length).toBe(0);

    // Retry -> MFA opens -> Valid TOTP -> download initiated cleanly via ephemeral safe anchor!
    firstDownloadThrowsMfa = true;
    fireEvent.click(screen.getAllByRole("button", { name: /^Download CSV/i })[0]!);
    const mfa2 = await screen.findByRole("dialog", { name: /Verify your identity/i });
    fireEvent.change(within(mfa2).getByLabelText(/6-digit authenticator code/i), {
      target: { value: "123456" },
    });
    fireEvent.click(within(mfa2).getByRole("button", { name: /Verify & continue/i }));

    await waitFor(() => expect(clickedLinks.length).toBe(1));
    expect(clickedLinks[0]).toEqual({
      href: "https://exports.commerceos.example/bucket/sales.csv?X-Amz-Signature=sig123",
      rel: "noopener noreferrer",
      referrerPolicy: "no-referrer",
      download: "sales-a.csv",
    });
    expect(document.querySelectorAll("a[download]").length).toBe(0); // Removed immediately
    await screen.findByText("Download initiated");
    expect(window.localStorage.length + window.sessionStorage.length).toBe(0);
    expect(document.body.textContent ?? "").not.toContain("X-Amz-Signature=sig123");
  });

  it("blocks unsafe signed URLs, does not lock unrelated rows, handles uncertain errors without retry loops, and refreshes on 409", async () => {
    const clickedCount = vi
      .spyOn(HTMLAnchorElement.prototype, "click")
      .mockImplementation(() => {});
    const jobA = makeJob({ id: "aaaaaaaa-1111-4111-8111-111111111111", fileName: "sales-a.csv" });
    const jobB = makeJob({
      id: "bbbbbbbb-2222-4222-8222-222222222222",
      type: "TAX",
      fileName: "tax-b.csv",
    });

    let resolveJobA!: (val: MerchantExportDownloadResponse) => void;
    let listCalls = 0;
    let jobBCalls = 0;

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
        if (path.includes("aaaaaaaa") && path.endsWith("/download")) {
          return new Promise<MerchantExportDownloadResponse>((resolve) => {
            resolveJobA = resolve;
          });
        }
        if (path.includes("bbbbbbbb") && path.endsWith("/download")) {
          jobBCalls += 1;
          if (jobBCalls === 1) {
            throw new MerchantApiError({
              kind: "NETWORK",
              status: 0,
              code: "NETWORK_ERROR",
              title: "Interrupted",
              detail: "Network dropped",
              violations: [],
            });
          }
          throw new MerchantApiError({
            kind: "CONFLICT",
            status: 409,
            code: "CONFLICT",
            title: "Expired",
            detail: "Export artifact has expired.",
            violations: [],
          });
        }
        listCalls += 1;
        return { items: [jobA, jobB], hasMore: false, nextCursor: undefined };
      }),
    });

    renderExports(apiClient);
    const btns = await screen.findAllByRole(
      "button",
      { name: /^Download CSV/i },
      { timeout: 5000 },
    );
    expect(btns.length).toBe(2);

    // Start job A -> job B stays enabled!
    fireEvent.click(btns[0]!);
    expect(btns[1]!.hasAttribute("disabled")).toBe(false);

    // Trigger job B network failure -> shows warning, zero auto-retry loop
    fireEvent.click(btns[1]!);
    await screen.findByText(/Download response interrupted/i);
    expect(jobBCalls).toBe(1);

    // Trigger job B again -> 409 triggers authoritative list refresh
    const listBefore409 = listCalls;
    fireEvent.click(screen.getAllByRole("button", { name: /^Download CSV/i })[1]!);
    await waitFor(() => expect(listCalls).toBeGreaterThan(listBefore409));

    // Resolve job A with unsafe URL -> blocked!
    resolveJobA(makeDownload({ downloadUrl: "javascript:alert(1)" }));
    await screen.findByText(/Download blocked/i);
    expect(clickedCount).not.toHaveBeenCalled();
  });

  it("exposes Download CSV inside ExportJobDetailDialog when downloadable", async () => {
    const clicked = vi.spyOn(HTMLAnchorElement.prototype, "click").mockImplementation(() => {});
    const jobA = makeJob({ id: "aaaaaaaa-1111-4111-8111-111111111111", fileName: "sales-a.csv" });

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
        if (path.endsWith("/download")) return makeDownload({ fileName: "sales-a.csv" });
        if (path.includes("aaaaaaaa")) return jobA;
        return { items: [jobA], hasMore: false, nextCursor: undefined };
      }),
    });

    renderExports(apiClient);
    fireEvent.click(await screen.findByRole("button", { name: /^Details/i }, { timeout: 5000 }));
    const dlg = await screen.findByRole("dialog", { name: /Export job aaaaaaaa/i });
    fireEvent.click(await within(dlg).findByRole("button", { name: /Download CSV/i }));
    await waitFor(() => expect(clicked).toHaveBeenCalledTimes(1));
    await within(dlg).findByText("Download initiated");
  });
});
