import { describe, expect, it } from "vitest";
import {
  CSRF_HEADER_NAME,
  IF_MATCH_HEADER_NAME,
  TENANT_HEADER_NAME,
  createApiClientConfig,
  createCredentialedRequestInit,
  hasWorkspacePermission,
  type LoginRequest,
  type MerchantWorkspaceSummary,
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
});
