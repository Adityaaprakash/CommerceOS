import type {
  InitiateMediaUploadRequest,
  InitiateMediaUploadResponse,
  ProductImageListResponse,
  ProductImageResponse,
  UpdateProductImageRequest,
  UploadAuthorizationDto,
} from "@commerceos/api-client";
import type { MerchantApiClient } from "../../../lib/api/merchant-client";
import { validateImageUploadUrl } from "../validation/media-validation";

export function initiateMediaUpload(
  apiClient: MerchantApiClient,
  payload: InitiateMediaUploadRequest,
  signal?: AbortSignal,
): Promise<InitiateMediaUploadResponse> {
  return apiClient.request<InitiateMediaUploadResponse>("/merchant/media/uploads", {
    method: "POST",
    includeTenantHeader: true,
    body: payload,
    signal,
  });
}

export function completeMediaUpload(
  apiClient: MerchantApiClient,
  mediaId: string,
  expectedVersion: number,
  signal?: AbortSignal,
): Promise<ProductImageResponse> {
  return apiClient.request<ProductImageResponse>(
    `/merchant/media/uploads/${encodeURIComponent(mediaId)}/complete`,
    {
      method: "POST",
      includeTenantHeader: true,
      ifMatchVersion: expectedVersion,
      signal,
    },
  );
}

export function getMediaUploadStatus(
  apiClient: MerchantApiClient,
  mediaId: string,
  signal?: AbortSignal,
): Promise<ProductImageResponse> {
  return apiClient.request<ProductImageResponse>(
    `/merchant/media/uploads/${encodeURIComponent(mediaId)}`,
    {
      method: "GET",
      includeTenantHeader: true,
      signal,
    },
  );
}

export function listProductImages(
  apiClient: MerchantApiClient,
  productId: string,
  signal?: AbortSignal,
): Promise<ProductImageListResponse> {
  return apiClient.request<ProductImageListResponse>(
    `/merchant/products/${encodeURIComponent(productId)}/images`,
    {
      method: "GET",
      includeTenantHeader: true,
      signal,
    },
  );
}

export function updateProductImage(
  apiClient: MerchantApiClient,
  productId: string,
  mediaId: string,
  expectedVersion: number,
  payload: UpdateProductImageRequest,
  signal?: AbortSignal,
): Promise<ProductImageResponse> {
  return apiClient.request<ProductImageResponse>(
    `/merchant/products/${encodeURIComponent(productId)}/images/${encodeURIComponent(mediaId)}`,
    {
      method: "PATCH",
      includeTenantHeader: true,
      ifMatchVersion: expectedVersion,
      body: payload,
      signal,
    },
  );
}

export interface PresignedUploadOptions {
  readonly signal?: AbortSignal;
  readonly onProgress?: (percent: number, loadedBytes: number, totalBytes: number) => void;
}

export class PresignedUploadError extends Error {
  readonly code: "INVALID_UPLOAD_URL" | "ABORTED" | "NETWORK_ERROR" | "UPLOAD_REJECTED";
  readonly status?: number;
  readonly bytesStarted: boolean;

  constructor(
    code: PresignedUploadError["code"],
    message: string,
    options?: { readonly status?: number; readonly bytesStarted?: boolean },
  ) {
    super(message);
    this.name = "PresignedUploadError";
    this.code = code;
    this.status = options?.status;
    this.bytesStarted = Boolean(options?.bytesStarted);
  }
}

/**
 * Executes a narrowly scoped presigned POST upload directly to object storage.
 *
 * Security invariants:
 * - Never sends merchant cookies (`withCredentials = false`).
 * - Never sends `Authorization`, `X-CSRF-Token`, or `X-Tenant-Id`.
 * - Never logs, persists, or rewrites the signed URL or its query parameters.
 * - Appends server-issued `formFields` strictly before `file` as required by S3/MinIO POST policies.
 */
export function uploadFileToPresignedPost(
  authorization: UploadAuthorizationDto,
  file: File,
  options: PresignedUploadOptions = {},
): Promise<void> {
  if ((authorization.method ?? "POST").toUpperCase() !== "POST") {
    return Promise.reject(
      new PresignedUploadError(
        "INVALID_UPLOAD_URL",
        "Unsupported upload authorization method; expected POST.",
      ),
    );
  }
  const urlCheck = validateImageUploadUrl(authorization.url);
  if (!urlCheck.ok) {
    return Promise.reject(new PresignedUploadError("INVALID_UPLOAD_URL", urlCheck.error));
  }

  return new Promise<void>((resolve, reject) => {
    const xhr = new XMLHttpRequest();
    let bytesStarted = false;
    let settled = false;

    const cleanup = () => {
      options.signal?.removeEventListener("abort", handleAbort);
    };
    const fail = (err: PresignedUploadError) => {
      if (settled) return;
      settled = true;
      cleanup();
      reject(err);
    };
    const handleAbort = () => {
      xhr.abort();
      fail(
        new PresignedUploadError(
          "ABORTED",
          bytesStarted
            ? "Upload aborted after data transfer began. Cancellation does not confirm removal from quarantine storage."
            : "Upload canceled before transfer completed.",
          { bytesStarted },
        ),
      );
    };

    if (options.signal?.aborted) {
      fail(new PresignedUploadError("ABORTED", "Upload canceled before starting."));
      return;
    }
    options.signal?.addEventListener("abort", handleAbort, { once: true });

    xhr.open("POST", urlCheck.url, true);
    xhr.withCredentials = false;

    const blockedHeaderNames = new Set([
      "authorization",
      "cookie",
      "x-csrf-token",
      "x-tenant-id",
      "x-internal-tenant-host",
    ]);
    for (const [name, value] of Object.entries(authorization.requiredHeaders ?? {})) {
      if (!blockedHeaderNames.has(name.toLowerCase())) {
        xhr.setRequestHeader(name, value);
      }
    }

    xhr.upload.addEventListener("progress", (event) => {
      if (event.loaded > 0) {
        bytesStarted = true;
      }
      if (event.lengthComputable && event.total > 0) {
        const pct = Math.min(100, Math.round((event.loaded / event.total) * 100));
        options.onProgress?.(pct, event.loaded, event.total);
      }
    });

    xhr.addEventListener("load", () => {
      if (settled) return;
      if (xhr.status >= 200 && xhr.status < 300) {
        settled = true;
        cleanup();
        options.onProgress?.(100, file.size, file.size);
        resolve();
        return;
      }
      fail(
        new PresignedUploadError(
          "UPLOAD_REJECTED",
          `Object storage rejected the upload (HTTP ${xhr.status}).`,
          { status: xhr.status, bytesStarted: true },
        ),
      );
    });

    xhr.addEventListener("error", () => {
      fail(
        new PresignedUploadError(
          "NETWORK_ERROR",
          "Network error during upload to storage. Transfer outcome may be uncertain — check status before retrying.",
          { bytesStarted },
        ),
      );
    });

    xhr.addEventListener("abort", () => {
      fail(
        new PresignedUploadError(
          "ABORTED",
          bytesStarted
            ? "Upload aborted after data transfer began. Cancellation does not confirm removal from quarantine storage."
            : "Upload canceled.",
          { bytesStarted },
        ),
      );
    });

    const formData = new FormData();
    for (const [fieldName, fieldValue] of Object.entries(authorization.formFields ?? {})) {
      formData.append(fieldName, fieldValue);
    }
    formData.append("file", file);
    xhr.send(formData);
  });
}
