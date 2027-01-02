import type { ProductImageResponse } from "@commerceos/api-client";
import { ALLOWED_MEDIA_CONTENT_TYPES, MAX_MEDIA_UPLOAD_BYTES } from "@commerceos/validation";
import { isMerchantApiError } from "../../../lib/api/errors";

export type ProductImageStatus = NonNullable<ProductImageResponse["status"]>;

export const MAX_IMAGE_ALT_TEXT_LENGTH = 300;
export const MEDIA_POLL_INTERVAL_MS = 2000;
export const MEDIA_MAX_POLL_ATTEMPTS = 20;
export const SUPPORTED_IMAGE_EXTENSIONS = [".jpg", ".jpeg", ".png"] as const;

export function isMediaEntitlementBlockedError(error: unknown): boolean {
  if (!isMerchantApiError(error)) return false;
  const code = error.code?.toUpperCase() ?? "";
  const detail = error.detail.toLowerCase();
  return (
    code === "TENANT_RESTRICTED" ||
    code === "STORAGE_QUOTA_EXCEEDED" ||
    code === "PLAN_LIMIT_REACHED" ||
    ((error.status === 403 || error.status === 409) &&
      (detail.includes("entitlement") ||
        detail.includes("storage") ||
        detail.includes("limit") ||
        detail.includes("restricted")))
  );
}

export type FileValidationResult =
  | { readonly ok: true; readonly contentType: "image/jpeg" | "image/png" }
  | { readonly ok: false; readonly error: string };

export function validateSelectedImageFile(file: {
  readonly name: string;
  readonly type: string;
  readonly size: number;
}): FileValidationResult {
  const lowerName = file.name.trim().toLowerCase();
  if (lowerName.endsWith(".svg") || file.type.trim().toLowerCase().includes("svg")) {
    return {
      ok: false,
      error: "SVG images are not permitted. Upload a JPEG or PNG image (max 10 MB).",
    };
  }
  const normalizedType = file.type.trim().toLowerCase().split(";")[0]?.trim() ?? "";
  if (
    !ALLOWED_MEDIA_CONTENT_TYPES.includes(
      normalizedType as (typeof ALLOWED_MEDIA_CONTENT_TYPES)[number],
    )
  ) {
    return {
      ok: false,
      error:
        "Unsupported image format. Only image/jpeg (.jpg/.jpeg) and image/png (.png) are accepted.",
    };
  }
  const hasMatchingExt =
    normalizedType === "image/jpeg"
      ? lowerName.endsWith(".jpg") || lowerName.endsWith(".jpeg")
      : lowerName.endsWith(".png");
  if (!hasMatchingExt) {
    return {
      ok: false,
      error: `File extension does not match declared MIME type (${normalizedType}).`,
    };
  }
  if (!Number.isFinite(file.size) || file.size < 1) {
    return { ok: false, error: "Selected file is empty." };
  }
  if (file.size > MAX_MEDIA_UPLOAD_BYTES) {
    return {
      ok: false,
      error: `File exceeds the ${formatMediaBytes(MAX_MEDIA_UPLOAD_BYTES)} maximum upload size (${formatMediaBytes(file.size)} selected).`,
    };
  }
  return { ok: true, contentType: normalizedType as "image/jpeg" | "image/png" };
}

export type UploadUrlValidationResult =
  | { readonly ok: true; readonly url: string; readonly originLabel: string }
  | { readonly ok: false; readonly error: string };

/**
 * Validates that a server-issued signed upload URL uses `https:` (or `http:` strictly for
 * loopback local MinIO/Silo), contains no embedded credentials, and is never rewritten.
 */
export function validateImageUploadUrl(rawUrl: string | undefined): UploadUrlValidationResult {
  if (!rawUrl || typeof rawUrl !== "string") {
    return { ok: false, error: "Upload authorization URL is missing." };
  }
  let parsed: URL;
  try {
    parsed = new URL(rawUrl);
  } catch {
    return { ok: false, error: "Upload authorization URL is malformed." };
  }
  if (parsed.username || parsed.password) {
    return { ok: false, error: "Upload authorization URL must not embed credentials." };
  }
  const isLoopback =
    parsed.hostname === "localhost" ||
    parsed.hostname === "127.0.0.1" ||
    parsed.hostname === "[::1]";
  if (parsed.protocol !== "https:" && !(parsed.protocol === "http:" && isLoopback)) {
    return {
      ok: false,
      error: "Upload authorization URL must use HTTPS (HTTP allowed only on loopback storage).",
    };
  }
  return { ok: true, url: rawUrl, originLabel: parsed.origin };
}

export function formatMediaBytes(bytes: number | undefined): string {
  if (typeof bytes !== "number" || !Number.isFinite(bytes) || bytes < 0) {
    return "—";
  }
  if (bytes < 1024) {
    return `${bytes} B`;
  }
  if (bytes < 1024 * 1024) {
    return `${(bytes / 1024).toFixed(1)} KB`;
  }
  return `${(bytes / (1024 * 1024)).toFixed(2)} MB`;
}

export function getMediaStatusMeta(status: ProductImageStatus | undefined): {
  readonly label: string;
  readonly tone: "success" | "warning" | "danger" | "neutral" | "info";
  readonly description: string;
  readonly isPending: boolean;
  readonly isTerminal: boolean;
} {
  switch (status) {
    case "PUBLISHED":
      return {
        label: "Published",
        tone: "success",
        description: "Passed malware scanning and EXIF-stripping sanitization.",
        isPending: false,
        isTerminal: true,
      };
    case "SCANNING":
      return {
        label: "Scanning",
        tone: "info",
        description: "ClamAV malware scan and image sanitization in progress.",
        isPending: true,
        isTerminal: false,
      };
    case "QUARANTINED":
      return {
        label: "Queued for scan",
        tone: "info",
        description: "Staged in private quarantine awaiting ClamAV verification.",
        isPending: true,
        isTerminal: false,
      };
    case "UPLOADING":
      return {
        label: "Awaiting upload",
        tone: "warning",
        description: "Upload authorization issued; transfer not yet finalized.",
        isPending: false,
        isTerminal: false,
      };
    case "REJECTED":
      return {
        label: "Rejected",
        tone: "danger",
        description: "Blocked by security or image-sanitization policy. Cannot be published.",
        isPending: false,
        isTerminal: true,
      };
    default:
      return {
        label: "Unknown",
        tone: "neutral",
        description: "Media status unavailable.",
        isPending: false,
        isTerminal: false,
      };
  }
}

export function sortProductImages(images: readonly ProductImageResponse[]): ProductImageResponse[] {
  return [...images].sort((a, b) => {
    const orderDiff = (a.sortOrder ?? 0) - (b.sortOrder ?? 0);
    if (orderDiff !== 0) return orderDiff;
    const timeDiff = String(a.createdAt ?? "").localeCompare(String(b.createdAt ?? ""));
    if (timeDiff !== 0) return timeDiff;
    return String(a.id ?? "").localeCompare(String(b.id ?? ""));
  });
}

export function getPrimaryPublishedImageId(
  sortedImages: readonly ProductImageResponse[],
): string | null {
  const firstReady = sortedImages.find(
    (img) =>
      img.status === "PUBLISHED" &&
      img.active &&
      typeof img.altText === "string" &&
      img.altText.trim().length > 0 &&
      Boolean(img.id),
  );
  return firstReady?.id ?? null;
}

export function isImagePublishedReady(image: ProductImageResponse): boolean {
  return (
    image.status === "PUBLISHED" &&
    Boolean(image.active) &&
    typeof image.altText === "string" &&
    image.altText.trim().length > 0
  );
}
