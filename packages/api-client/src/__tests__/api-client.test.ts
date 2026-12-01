import { describe, expect, it } from "vitest";
import {
  CSRF_HEADER_NAME,
  IF_MATCH_HEADER_NAME,
  TENANT_HEADER_NAME,
  createApiClientConfig,
  createCredentialedRequestInit,
  hasWorkspacePermission,
  type CreateProductRequest,
  type CreateSizeGuideRequest,
  type LoginRequest,
  type MerchantWorkspaceSummary,
  type ProblemDetails,
  type ProductPageResponse,
} from "../index";

describe("@commerceos/api-client foundation", () => {
  it("normalizes trailing slashes in baseUrl", () => {
    const config = createApiClientConfig({ baseUrl: "https://example.test/api/v1///" });
    expect(config.baseUrl).toBe("https://example.test/api/v1");
  });

  it("builds credentialed mutation request with in-memory CSRF header and no-store cache", () => {
    const payload: LoginRequest = { email: "buyer@example.com", password: "StrongPassword!123" };
    const init = createCredentialedRequestInit({
      method: "POST",
      csrfToken: "csrf-token-value",
      body: payload,
    });
    expect(init.credentials).toBe("include");
    expect(init.cache).toBe("no-store");
    expect(init.headers).toEqual({
      "Content-Type": "application/json",
      [CSRF_HEADER_NAME]: "csrf-token-value",
    });
    expect(init.body).toBe(JSON.stringify(payload));
  });

  it("omits CSRF header on safe GET requests", () => {
    const init = createCredentialedRequestInit({
      method: "GET",
      csrfToken: "should-not-leak-on-get",
    });
    expect(init.credentials).toBe("include");
    expect(init.headers).toEqual({});
  });

  it("attaches explicit per-request X-Tenant-Id and If-Match ETag without global mutable state", () => {
    const tenantA = "11111111-1111-1111-1111-111111111111";
    const tenantB = "22222222-2222-2222-2222-222222222222";

    const tabARequest = createCredentialedRequestInit({
      method: "GET",
      tenantId: tenantA,
    });
    const tabBRequest = createCredentialedRequestInit({
      method: "PATCH",
      tenantId: tenantB,
      ifMatchVersion: 4,
      csrfToken: "csrf-merchant-tab-b",
      body: { systemRole: "MANAGER", extraPermissions: ["REFUND_INITIATE"] },
    });

    expect(tabARequest.headers).toEqual({ [TENANT_HEADER_NAME]: tenantA });
    expect(tabBRequest.headers).toEqual({
      [TENANT_HEADER_NAME]: tenantB,
      [IF_MATCH_HEADER_NAME]: '"4"',
      "Content-Type": "application/json",
      [CSRF_HEADER_NAME]: "csrf-merchant-tab-b",
    });
    expect(() => createCredentialedRequestInit({ method: "GET", tenantId: "   " })).toThrow();
  });

  it("evaluates workspace effective permissions accurately", () => {
    const workspace: MerchantWorkspaceSummary = {
      tenantId: "11111111-1111-1111-1111-111111111111",
      slug: "kitroom",
      name: "Kitroom",
      systemRole: "MANAGER",
      extraPermissions: ["REFUND_INITIATE"],
      effectivePermissions: ["CATALOG_READ", "CATALOG_WRITE", "REFUND_INITIATE"],
      mfaMandatory: true,
    };
    expect(hasWorkspacePermission(workspace, "REFUND_INITIATE")).toBe(true);
    expect(hasWorkspacePermission(workspace, "STAFF_ADMIN")).toBe(false);
  });

  it("keeps concurrent tenant request headers isolated and never reads or writes web storage", async () => {
    const kitroomId = "2993ba88-185c-47ff-8bcf-7aa8f2e5d3fa";
    const loomcraftId = "4158bb97-1b7e-4c01-9795-8afa84708621";

    const origLocal = Object.getOwnPropertyDescriptor(globalThis, "localStorage");
    const origSession = Object.getOwnPropertyDescriptor(globalThis, "sessionStorage");
    Object.defineProperty(globalThis, "localStorage", {
      configurable: true,
      get() {
        throw new Error("localStorage access is forbidden");
      },
    });
    Object.defineProperty(globalThis, "sessionStorage", {
      configurable: true,
      get() {
        throw new Error("sessionStorage access is forbidden");
      },
    });

    try {
      const [kitInit, loomInit] = await Promise.all([
        Promise.resolve().then(() =>
          createCredentialedRequestInit({
            method: "GET",
            tenantId: kitroomId,
          }),
        ),
        Promise.resolve().then(() =>
          createCredentialedRequestInit({
            method: "DELETE",
            tenantId: loomcraftId,
            ifMatchVersion: 7,
            csrfToken: "csrf-loom-isolated",
          }),
        ),
      ]);

      expect(kitInit.headers).toEqual({ [TENANT_HEADER_NAME]: kitroomId });
      expect(loomInit.headers).toEqual({
        [TENANT_HEADER_NAME]: loomcraftId,
        [IF_MATCH_HEADER_NAME]: '"7"',
        [CSRF_HEADER_NAME]: "csrf-loom-isolated",
      });

      const sampleProblem: ProblemDetails = {
        type: "https://commerceos.example/problems/forbidden",
        title: "Forbidden",
        status: 403,
        detail: "Workspace membership is required.",
        instance: "/api/v1/merchant/staff",
        code: "MEMBERSHIP_REQUIRED",
        traceId: "trace-123",
        violations: [],
      };
      expect(sampleProblem.code).toBe("MEMBERSHIP_REQUIRED");

      const productReq: CreateProductRequest = {
        title: "Stoneware Vase",
        slug: "stoneware-vase",
        taxClass: "STANDARD",
        hsnCode: "69139000",
        countryOfOrigin: "IN",
        codAllowed: true,
      };
      const guideReq: CreateSizeGuideRequest = {
        code: "vase-dims",
        title: "Vase Dimensions",
        unitDefault: "CM",
        measurements: {
          columns: [{ key: "height", label: "Height" }],
          rows: [{ label: "Tall", values: { height: 28 } }],
        },
      };
      const emptyPage: ProductPageResponse = { items: [], hasMore: false };
      expect(productReq.slug).toBe("stoneware-vase");
      expect(guideReq.unitDefault).toBe("CM");
      expect(emptyPage.hasMore).toBe(false);
    } finally {
      if (origLocal) {
        Object.defineProperty(globalThis, "localStorage", origLocal);
      } else {
        delete (globalThis as { localStorage?: unknown }).localStorage;
      }
      if (origSession) {
        Object.defineProperty(globalThis, "sessionStorage", origSession);
      } else {
        delete (globalThis as { sessionStorage?: unknown }).sessionStorage;
      }
    }
  });
});
