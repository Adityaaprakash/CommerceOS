import { describe, expect, it } from "vitest";
import {
  CSRF_HEADER_NAME,
  IDEMPOTENCY_KEY_HEADER_NAME,
  IF_MATCH_HEADER_NAME,
  TENANT_HEADER_NAME,
  buildPresignedUploadRequest,
  buildStorefrontProductsQuery,
  createApiClientConfig,
  createCredentialedRequestInit,
  createPublicStorefrontRequestInit,
  hasWorkspacePermission,
  type CategoryResponse,
  type CollectionResponse,
  type CreateAddonRequest,
  type CreateAttributeRequest,
  type CreateProductRequest,
  type CreateSizeGuideRequest,
  type CreateVariantRequest,
  type InitiateMediaUploadRequest,
  type LoginRequest,
  type MerchantWorkspaceSummary,
  type ProblemDetails,
  type ProductPageResponse,
  type PublicProductAddon,
  type PublicProductPage,
  type ReplaceProductAddonsRequest,
  type StorefrontConfigResponse,
  type StorefrontPageResponse,
  type UploadAuthorizationDto,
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

  it("attaches validated Idempotency-Key header when supplied", () => {
    const init = createCredentialedRequestInit({
      method: "POST",
      csrfToken: "csrf-order",
      idempotencyKey: "cos-order-1234",
      body: { quoteId: "11111111-1111-4111-8111-111111111111", paymentMethod: "COD" },
    });
    expect(init.headers).toEqual({
      "Content-Type": "application/json",
      [CSRF_HEADER_NAME]: "csrf-order",
      [IDEMPOTENCY_KEY_HEADER_NAME]: "cos-order-1234",
    });
    expect(() =>
      createCredentialedRequestInit({
        method: "POST",
        idempotencyKey: "has space inside",
      }),
    ).toThrow();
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

      const attrReq: CreateAttributeRequest = {
        code: "capacity",
        label: "Capacity",
        type: "SELECT",
        variantAxis: true,
      };
      const variantReq: CreateVariantRequest = {
        sku: "VES-500-M",
        pricePaise: 149900,
        weightG: 420,
      };
      const mediaReq: InitiateMediaUploadRequest = {
        productId: "11111111-1111-1111-1111-111111111111",
        contentType: "image/jpeg",
        sizeBytes: 1024,
        altText: "Studio shot",
      };
      expect(attrReq.code).toBe("capacity");
      expect(variantReq.weightG).toBe(420);
      expect(mediaReq.contentType).toBe("image/jpeg");

      const auth: UploadAuthorizationDto = {
        method: "POST",
        url: "https://s3.example.test/commerceos-quarantine",
        formFields: {
          key: "quarantine/tenant-1/media-1/upload-1",
          "Content-Type": "image/jpeg",
          Policy: "base64policy",
          "X-Amz-Signature": "sig123",
        },
        requiredHeaders: {
          Cookie: "__Host-cos_merchant=leaked",
          Authorization: "Bearer leaked",
          "X-CSRF-Token": "leaked-csrf",
          "X-Tenant-Id": "leaked-tenant",
        },
        maxBytes: 2048,
      };
      const file = new Blob([new Uint8Array([0xff, 0xd8, 0xff])], { type: "image/jpeg" });
      const uploadReq = buildPresignedUploadRequest(auth, file, "front.jpg");
      expect(uploadReq.url).toBe("https://s3.example.test/commerceos-quarantine");
      expect(uploadReq.init.method).toBe("POST");
      expect(uploadReq.init.credentials).toBe("omit");
      expect(uploadReq.init.headers).toEqual({});
      const entries = Array.from((uploadReq.init.body as FormData).entries());
      expect(entries[entries.length - 1]?.[0]).toBe("file");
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

  it("serializes storefront search parameters and anonymous GET options without tenant headers", () => {
    const query = buildStorefrontProductsQuery({
      q: "  linen  ",
      category: "home",
      attr: ["material:linen", "size:m"],
      minPrice: 50000,
      maxPrice: 250000,
      sort: "PRICE_ASC",
      limit: 12,
    });
    expect(query).toBe(
      "q=linen&category=home&attr=material%3Alinen&attr=size%3Am&minPrice=50000&maxPrice=250000&sort=PRICE_ASC&limit=12",
    );
    const reqInit = createPublicStorefrontRequestInit();
    expect(reqInit.method).toBe("GET");
    expect(reqInit.credentials).toBe("omit");
    expect(reqInit.cache).toBe("no-store");

    const catCheck: CategoryResponse = {
      id: "c1",
      slug: "apparel",
      title: "Apparel",
      active: true,
      effectiveActive: true,
    };
    const colCheck: CollectionResponse = {
      id: "k1",
      slug: "featured",
      title: "Featured",
      status: "PUBLISHED",
      revision: 2,
    };
    const cfgCheck: StorefrontConfigResponse = { publishedPageSlugs: ["about"] };
    const pageCheck: StorefrontPageResponse = { slug: "home", title: "Home", sections: [] };
    const prodPageCheck: PublicProductPage = { hasMore: false, items: [] };
    const addonReq: CreateAddonRequest = {
      code: "print_name",
      type: "TEXT",
      label: "Print Name",
      pricePaise: 15000,
      validationSchema: { maxGraphemes: 20, characterClass: "PRINT_LATIN_UPPER_DIGITS" },
    };
    const bindReq: ReplaceProductAddonsRequest = {
      bindings: [{ addonId: "a1", constraints: { required: false, maxGraphemesOverride: 15 } }],
    };
    const publicAddon: PublicProductAddon = {
      addonId: "a2",
      code: "print_number",
      type: "NUMBER",
      label: "Print Number",
      pricePaise: 5000,
      currency: "INR",
      constraints: { required: false, minDigits: 1, maxDigits: 2 },
    };
    expect(catCheck.slug).toBe("apparel");
    expect(colCheck.status).toBe("PUBLISHED");
    expect(cfgCheck.publishedPageSlugs).toEqual(["about"]);
    expect(pageCheck.slug).toBe("home");
    expect(prodPageCheck.hasMore).toBe(false);
    expect(addonReq.type).toBe("TEXT");
    expect(bindReq.bindings).toHaveLength(1);
    expect(publicAddon.constraints?.maxDigits).toBe(2);
  });
});
