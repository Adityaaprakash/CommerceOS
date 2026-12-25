import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { act, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { MemoryRouter } from "react-router";
import type {
  ProductImageResponse,
  ProductResponse,
  VariantResponse,
  WorkspaceListResponse,
} from "@commerceos/api-client";
import { AppProviders } from "../app/providers/AppProviders";
import { AppRouter } from "../app/routing/AppRouter";
import { uploadFileToPresignedPost } from "../features/catalog/api/media-api";
import {
  formatMediaBytes,
  getMediaStatusMeta,
  getPrimaryPublishedImageId,
  MEDIA_MAX_POLL_ATTEMPTS,
  MEDIA_POLL_INTERVAL_MS,
  sortProductImages,
  validateImageUploadUrl,
  validateSelectedImageFile,
} from "../features/catalog/validation/media-validation";
import { MerchantApiError } from "../lib/api/errors";
import type { MerchantApiClient } from "../lib/api/merchant-client";
import { createMerchantQueryClient } from "../lib/query/query-client";
import { createMockMerchantApiClient } from "./auth-test-helpers";

const KITROOM_ID = "11111111-1111-4111-8111-111111111111";

const PRODUCT_PUB: ProductResponse = {
  id: "prod-1",
  title: "Aero Training Knit Top",
  slug: "aero-training-knit-top",
  description: "Lightweight breathable knit.",
  status: "PUBLISHED",
  taxClass: "STANDARD",
  hsnCode: "61091000",
  countryOfOrigin: "IN",
  codAllowed: true,
  version: 2,
  createdAt: "2026-12-01T09:00:00Z",
  updatedAt: "2026-12-02T10:00:00Z",
};

const BASE_VARIANT: VariantResponse = {
  id: "var-1",
  productId: "prod-1",
  sku: "AERO-M",
  optionSignature: "size=m",
  pricePaise: 199900,
  currency: "INR",
  active: true,
  weightG: 220,
  options: [],
  version: 1,
};

const IMG_PUB_1: ProductImageResponse = {
  id: "img-1",
  productId: "prod-1",
  status: "PUBLISHED",
  active: true,
  altText: "Front studio angle",
  sortOrder: 0,
  expectedContentType: "image/png",
  expectedSizeBytes: 120000,
  verifiedContentType: "image/png",
  verifiedSizeBytes: 94200,
  checksum: "abcdef0123456789abcdef0123456789",
  derivativeWidth: 640,
  derivativeHeight: 800,
  objectKey: "media/t/p/img-1/d.png",
  version: 3,
  createdAt: "2026-12-01T10:00:00Z",
  updatedAt: "2026-12-01T10:01:00Z",
};

const IMG_PUB_2: ProductImageResponse = {
  ...IMG_PUB_1,
  id: "img-2",
  altText: "Rear detail view",
  sortOrder: 1,
  variantId: "var-1",
  version: 2,
  createdAt: "2026-12-01T10:02:00Z",
};

const IMG_REJECTED: ProductImageResponse = {
  id: "img-bad",
  productId: "prod-1",
  status: "REJECTED",
  active: false,
  altText: "Blocked upload",
  sortOrder: 2,
  expectedContentType: "image/png",
  expectedSizeBytes: 68,
  rejectionReason: "MALWARE_DETECTED: Uploaded media rejected by malware scanner.",
  version: 2,
  createdAt: "2026-12-01T10:03:00Z",
  updatedAt: "2026-12-01T10:03:05Z",
};

const IMG_SCANNING: ProductImageResponse = {
  id: "img-scan",
  productId: "prod-1",
  status: "SCANNING",
  active: true,
  altText: "Pending side angle",
  sortOrder: 3,
  expectedContentType: "image/jpeg",
  expectedSizeBytes: 85000,
  version: 2,
  createdAt: "2026-12-01T10:04:00Z",
  updatedAt: "2026-12-01T10:04:02Z",
};

function makeWorkspaces(readOnly = false): WorkspaceListResponse {
  return {
    workspaces: [
      {
        tenantId: KITROOM_ID,
        name: "Kitroom",
        slug: "kitroom",
        systemRole: readOnly ? "FULFILMENT" : "CATALOG",
        effectivePermissions: readOnly ? ["CATALOG_READ"] : ["CATALOG_READ", "CATALOG_WRITE"],
        extraPermissions: [],
        mfaMandatory: true,
      },
    ],
  };
}

function renderAtPath(apiClient: MerchantApiClient, initialPath: string) {
  return render(
    <MemoryRouter initialEntries={[initialPath]}>
      <AppProviders apiClient={apiClient} queryClient={createMerchantQueryClient()}>
        <AppRouter />
      </AppProviders>
    </MemoryRouter>,
  );
}

describe("media-validation & presigned upload helpers (Phase 9B.4)", () => {
  it("validates allowed image formats, rejects SVG/oversized/empty, and formats sizes", () => {
    expect(validateSelectedImageFile({ name: "hero.png", type: "image/png", size: 1024 })).toEqual({
      ok: true,
      contentType: "image/png",
    });
    expect(validateSelectedImageFile({ name: "hero.JPG", type: "image/jpeg", size: 2048 })).toEqual(
      { ok: true, contentType: "image/jpeg" },
    );
    expect(
      validateSelectedImageFile({ name: "icon.svg", type: "image/svg+xml", size: 120 }).ok,
    ).toBe(false);
    expect(
      validateSelectedImageFile({ name: "photo.webp", type: "image/webp", size: 120 }).ok,
    ).toBe(false);
    expect(
      validateSelectedImageFile({ name: "mismatch.png", type: "image/jpeg", size: 120 }).ok,
    ).toBe(false);
    expect(validateSelectedImageFile({ name: "empty.png", type: "image/png", size: 0 }).ok).toBe(
      false,
    );
    expect(
      validateSelectedImageFile({
        name: "huge.jpg",
        type: "image/jpeg",
        size: 10 * 1024 * 1024 + 1,
      }).ok,
    ).toBe(false);
    expect(formatMediaBytes(1536)).toBe("1.5 KB");
  });

  it("enforces HTTPS or loopback URLs without embedded credentials and sorts/identifies primary image", () => {
    expect(validateImageUploadUrl("https://s3.ap-south-1.amazonaws.com/bucket").ok).toBe(true);
    expect(validateImageUploadUrl("http://127.0.0.1:9000/commerceos-quarantine").ok).toBe(true);
    expect(validateImageUploadUrl("http://evil.example.com/upload").ok).toBe(false);
    expect(validateImageUploadUrl("https://user:pass@s3.example.com/b").ok).toBe(false);
    expect(validateImageUploadUrl("javascript:alert(1)").ok).toBe(false);

    const sorted = sortProductImages([IMG_REJECTED, IMG_PUB_2, IMG_PUB_1]);
    expect(sorted.map((i) => i.id)).toEqual(["img-1", "img-2", "img-bad"]);
    expect(getPrimaryPublishedImageId(sorted)).toBe("img-1");
    expect(getMediaStatusMeta("SCANNING").isPending).toBe(true);
    expect(getMediaStatusMeta("PUBLISHED").isTerminal).toBe(true);
  });

  it("uploads presigned POST with zero credentials/CSRF/tenant headers and appends file last", async () => {
    const opened: { method: string; url: string }[] = [];
    const setHeaders: [string, string][] = [];
    let withCreds: boolean | null = null;
    const sentForms: FormData[] = [];

    class MockXhr {
      withCredentials = true;
      status = 204;
      upload = {
        addEventListener: vi.fn((event: string, cb: (e: ProgressEvent) => void) => {
          if (event === "progress") {
            cb({ lengthComputable: true, loaded: 5, total: 10 } as ProgressEvent);
          }
        }),
      };
      private listeners = new Map<string, () => void>();
      open(method: string, url: string) {
        opened.push({ method, url });
      }
      setRequestHeader(k: string, v: string) {
        setHeaders.push([k, v]);
      }
      addEventListener(event: string, cb: () => void) {
        this.listeners.set(event, cb);
      }
      send(body: FormData) {
        withCreds = this.withCredentials;
        sentForms.push(body);
        this.listeners.get("load")?.();
      }
      abort() {
        this.listeners.get("abort")?.();
      }
    }

    const origXhr = globalThis.XMLHttpRequest;
    globalThis.XMLHttpRequest = MockXhr as unknown as typeof XMLHttpRequest;
    try {
      const progressCalls: number[] = [];
      const file = new File([new Uint8Array([1, 2, 3])], "studio.png", { type: "image/png" });
      await uploadFileToPresignedPost(
        {
          method: "POST",
          url: "http://127.0.0.1:9000/commerceos-quarantine",
          formFields: {
            key: "quarantine/t/m/u",
            Policy: "base64policy",
            "X-Amz-Signature": "sig",
          },
          requiredHeaders: {
            "X-CSRF-Token": "MUST_NOT_SEND",
            Authorization: "Bearer MUST_NOT_SEND",
            "X-Tenant-Id": "MUST_NOT_SEND",
          },
        },
        file,
        { onProgress: (pct) => progressCalls.push(pct) },
      );
      expect(opened).toEqual([
        { method: "POST", url: "http://127.0.0.1:9000/commerceos-quarantine" },
      ]);
      expect(withCreds).toBe(false);
      expect(setHeaders).toEqual([]);
      expect(progressCalls).toContain(100);
      const keys = sentForms[0] ? Array.from(sentForms[0].keys()) : [];
      expect(keys[keys.length - 1]).toBe("file");
    } finally {
      globalThis.XMLHttpRequest = origXhr;
    }
  });
});

describe("ProductMediaSection inside ProductEditorPage (Phase 9B.4)", () => {
  const createObjectURL = vi.fn(() => "blob:http://localhost/mock-preview");
  const revokeObjectURL = vi.fn();
  const originalCreateObjectURL = Object.getOwnPropertyDescriptor(URL, "createObjectURL");
  const originalRevokeObjectURL = Object.getOwnPropertyDescriptor(URL, "revokeObjectURL");

  beforeEach(() => {
    createObjectURL.mockClear();
    revokeObjectURL.mockClear();
    Object.defineProperty(URL, "createObjectURL", {
      value: createObjectURL,
      configurable: true,
      writable: true,
    });
    Object.defineProperty(URL, "revokeObjectURL", {
      value: revokeObjectURL,
      configurable: true,
      writable: true,
    });
  });

  afterEach(() => {
    vi.useRealTimers();
    if (originalCreateObjectURL) {
      Object.defineProperty(URL, "createObjectURL", originalCreateObjectURL);
    } else {
      delete (URL as unknown as Record<string, unknown>).createObjectURL;
    }
    if (originalRevokeObjectURL) {
      Object.defineProperty(URL, "revokeObjectURL", originalRevokeObjectURL);
    } else {
      delete (URL as unknown as Record<string, unknown>).revokeObjectURL;
    }
  });

  it("renders published/rejected images, revokes local preview, warns on dirty tab switch, and surfaces 403 entitlement", async () => {
    const apiClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => makeWorkspaces()),
      request: vi.fn(async (path: string, opts: { method: string }) => {
        if (path === "/merchant/products/prod-1" && opts.method === "GET") return PRODUCT_PUB;
        if (path === "/merchant/products/prod-1/variants") return { items: [BASE_VARIANT] };
        if (path === "/merchant/products/prod-1/images" && opts.method === "GET") {
          return { items: [IMG_PUB_1, IMG_PUB_2, IMG_REJECTED] };
        }
        if (path === "/merchant/media/uploads" && opts.method === "POST") {
          throw new MerchantApiError({
            kind: "FORBIDDEN",
            status: 403,
            code: "FORBIDDEN",
            title: "Access denied",
            detail: "Entitlement verification failed: quota limit cannot be verified",
          });
        }
        return { items: [], hasMore: false };
      }) as never,
    });

    const { unmount } = renderAtPath(apiClient, "/products/prod-1");
    await screen.findByRole(
      "heading",
      { level: 1, name: "Aero Training Knit Top" },
      { timeout: 10000 },
    );
    fireEvent.click(screen.getByRole("tab", { name: "Media" }));

    await screen.findByText("Front studio angle");
    expect(screen.getByText("Primary")).toBeInTheDocument();
    expect(screen.getByText(/MALWARE_DETECTED/i)).toBeInTheDocument();
    // Rejected image must not show Edit or Hide buttons (only 2 active images get them)
    expect(screen.getAllByRole("button", { name: "Edit" })).toHaveLength(2);

    // Reject SVG client-side
    const fileInput = document.getElementById("product-media-file-input") as HTMLInputElement;
    fireEvent.change(fileInput, {
      target: { files: [new File(["<svg/>"], "evil.svg", { type: "image/svg+xml" })] },
    });
    await screen.findByText(/SVG images are not permitted/i);

    // Choose valid PNG -> creates local preview -> attempt upload -> 403 preserves inputs
    fireEvent.change(fileInput, {
      target: {
        files: [new File([new Uint8Array([137, 80, 78, 71])], "front.png", { type: "image/png" })],
      },
    });
    await waitFor(() => expect(createObjectURL).toHaveBeenCalledTimes(1));
    fireEvent.change(screen.getByLabelText(/^Alt text/i), {
      target: { value: "Side profile studio shot" },
    });
    fireEvent.click(screen.getByRole("button", { name: "Upload image" }));
    await screen.findByText("Upload blocked by entitlement policy");
    expect(screen.getByLabelText(/^Alt text/i)).toHaveValue("Side profile studio shot");

    // Dirty tab switch triggers contextual media warning
    fireEvent.click(screen.getByRole("tab", { name: "Details" }));
    const dialog = await screen.findByRole("dialog");
    expect(within(dialog).getByText("Discard unsaved media changes?")).toBeInTheDocument();
    fireEvent.click(within(dialog).getByRole("button", { name: "Cancel" }));

    // Clear selected file revokes object URL
    fireEvent.click(screen.getByRole("button", { name: "Clear selected image" }));
    expect(revokeObjectURL).toHaveBeenCalledWith("blob:http://localhost/mock-preview");
    unmount();
  }, 15000);

  it("reorders images with If-Match PATCH, reports partial reorder failure honestly, and handles 422 last-image guard", async () => {
    const patchCalls: { path: string; ifMatch?: number | string; body?: unknown }[] = [];
    let failSecondSwap = true;

    const apiClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => makeWorkspaces()),
      request: vi.fn(
        async (
          path: string,
          opts: { method: string; ifMatchVersion?: number | string; body?: unknown },
        ) => {
          if (path === "/merchant/products/prod-1" && opts.method === "GET") return PRODUCT_PUB;
          if (path === "/merchant/products/prod-1/variants") return { items: [BASE_VARIANT] };
          if (path === "/merchant/products/prod-1/images" && opts.method === "GET") {
            return { items: [IMG_PUB_1, IMG_PUB_2] };
          }
          if (opts.method === "PATCH" && path.includes("/images/")) {
            patchCalls.push({ path, ifMatch: opts.ifMatchVersion, body: opts.body });
            if (failSecondSwap && patchCalls.length === 2) {
              throw new MerchantApiError({
                kind: "PRECONDITION_FAILED",
                status: 412,
                code: "PRECONDITION_FAILED",
                title: "Precondition failed",
                detail: "Version mismatch",
              });
            }
            if ((opts.body as { active?: boolean })?.active === false) {
              throw new MerchantApiError({
                kind: "VALIDATION",
                status: 422,
                code: "VALIDATION_FAILED",
                title: "Validation failed",
                detail:
                  "Published product cannot be left without an approved active image with alt text.",
              });
            }
            return { ...IMG_PUB_1, version: 4 };
          }
          return { items: [], hasMore: false };
        },
      ) as never,
    });

    const { unmount } = renderAtPath(apiClient, "/products/prod-1");
    await screen.findByRole(
      "heading",
      { level: 1, name: "Aero Training Knit Top" },
      { timeout: 10000 },
    );
    fireEvent.click(screen.getByRole("tab", { name: "Media" }));
    await screen.findByText("Front studio angle");

    fireEvent.click(screen.getByRole("button", { name: "Move image 1 down" }));
    await screen.findByText("Partial image reorder");
    expect(patchCalls[0]?.ifMatch).toBe(3);
    expect(patchCalls[1]?.ifMatch).toBe(2);

    // Hide confirmation triggers real 422 error display
    failSecondSwap = false;
    fireEvent.click(screen.getAllByRole("button", { name: "Hide" })[0]!);
    const confirm = await screen.findByRole("dialog");
    fireEvent.click(within(confirm).getByRole("button", { name: "Hide image" }));
    await screen.findByText("Cannot hide image");
    expect(
      screen.getByText(/cannot be left without an approved active image/i),
    ).toBeInTheDocument();
    unmount();
  });

  it("stops bounded scan polling after max attempts without marking pending media clean, and hides mutations for read-only roles", async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    const apiClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => makeWorkspaces(true)),
      request: vi.fn(async (path: string) => {
        if (path === "/merchant/products/prod-1") return PRODUCT_PUB;
        if (path.endsWith("/variants")) return { items: [BASE_VARIANT] };
        if (path.endsWith("/images")) return { items: [IMG_SCANNING] };
        return { items: [], hasMore: false };
      }) as never,
    });

    const { unmount } = renderAtPath(apiClient, "/products/prod-1");
    await screen.findByRole(
      "heading",
      { level: 1, name: "Aero Training Knit Top" },
      { timeout: 10000 },
    );
    fireEvent.click(screen.getByRole("tab", { name: "Media" }));
    await screen.findByText("Pending side angle");
    const galleryCard =
      screen.getByText(/Product gallery \(1\)/i).closest("section") ?? document.body;
    expect(screen.queryByRole("button", { name: "Upload image" })).not.toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Hide" })).not.toBeInTheDocument();
    expect(within(galleryCard).queryByText("Published")).not.toBeInTheDocument();
    expect(within(galleryCard).getByText("Scanning")).toBeInTheDocument();

    for (let i = 0; i <= MEDIA_MAX_POLL_ATTEMPTS + 1; i++) {
      await act(async () => {
        await vi.advanceTimersByTimeAsync(MEDIA_POLL_INTERVAL_MS);
      });
    }
    expect(screen.getByText("Scan status still pending")).toBeInTheDocument();
    expect(within(galleryCard).queryByText("Published")).not.toBeInTheDocument();
    unmount();
  });
});
