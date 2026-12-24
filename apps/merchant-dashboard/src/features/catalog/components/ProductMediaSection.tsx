import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  ArrowDown,
  ArrowUp,
  EyeOff,
  Image as ImageIcon,
  RefreshCw,
  RotateCcw,
  ShieldAlert,
  ShieldCheck,
  Upload,
  X,
} from "lucide-react";
import type { ProductImageResponse } from "@commerceos/api-client";
import {
  Alert,
  Badge,
  Button,
  EmptyState,
  ErrorState,
  Field,
  Input,
  Select,
  Skeleton,
} from "@commerceos/ui";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { ConfirmDialog } from "../../../components/feedback/ConfirmDialog";
import { SurfaceCard } from "../../../components/layout/PagePrimitives";
import { getMerchantErrorMessage, isMerchantApiError } from "../../../lib/api/errors";
import { merchantQueryKeys } from "../../../lib/query/query-keys";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import { listProductVariants } from "../api/catalog-api";
import {
  completeMediaUpload,
  initiateMediaUpload,
  listProductImages,
  PresignedUploadError,
  updateProductImage,
  uploadFileToPresignedPost,
} from "../api/media-api";
import {
  formatMediaBytes,
  getMediaStatusMeta,
  getPrimaryPublishedImageId,
  isMediaEntitlementBlockedError,
  MAX_IMAGE_ALT_TEXT_LENGTH,
  MEDIA_MAX_POLL_ATTEMPTS,
  MEDIA_POLL_INTERVAL_MS,
  sortProductImages,
  validateSelectedImageFile,
} from "../validation/media-validation";

export interface ProductMediaSectionProps {
  readonly tenantId: string;
  readonly productId: string;
  readonly productStatus: "DRAFT" | "PUBLISHED" | "ARCHIVED" | undefined;
  readonly isArchived: boolean;
  readonly readOnly: boolean;
  readonly onDirtyChange?: (dirty: boolean) => void;
}

type UploadPhase =
  | { readonly kind: "idle" }
  | { readonly kind: "authorizing" }
  | { readonly kind: "uploading"; readonly percent: number }
  | { readonly kind: "completing" }
  | { readonly kind: "queued"; readonly mediaId: string }
  | { readonly kind: "entitlement_blocked"; readonly message: string }
  | { readonly kind: "uncertain"; readonly message: string }
  | { readonly kind: "error"; readonly message: string };

interface RowEditDraft {
  readonly altText: string;
  readonly variantId: string;
}

export function ProductMediaSection({
  tenantId,
  productId,
  productStatus,
  isArchived,
  readOnly,
  onDirtyChange,
}: ProductMediaSectionProps) {
  const { apiClient } = useMerchantRuntime();
  const { captureRequestScope, isScopeCurrent, beginPendingMutation } = useMerchantWorkspace();
  const queryClient = useQueryClient();

  const fileInputRef = useRef<HTMLInputElement | null>(null);
  const uploadAbortRef = useRef<AbortController | null>(null);
  const inFlightUploadRef = useRef(false);
  const previewUrlRef = useRef<string | null>(null);

  const [selectedFile, setSelectedFile] = useState<File | null>(null);
  const [selectedMime, setSelectedMime] = useState<"image/jpeg" | "image/png" | null>(null);
  const [localPreviewUrl, setLocalPreviewUrl] = useState<string | null>(null);
  const [fileError, setFileError] = useState<string | null>(null);
  const [altText, setAltText] = useState("");
  const [selectedVariantId, setSelectedVariantId] = useState("");
  const [dragActive, setDragActive] = useState(false);
  const [uploadPhase, setUploadPhase] = useState<UploadPhase>({ kind: "idle" });

  const [editingId, setEditingId] = useState<string | null>(null);
  const [editDraft, setEditDraft] = useState<RowEditDraft | null>(null);
  const [mutatingId, setMutatingId] = useState<string | null>(null);
  const [deactivateTarget, setDeactivateTarget] = useState<ProductImageResponse | null>(null);
  const [pollAttempts, setPollAttempts] = useState(0);
  const [pollTimedOut, setPollTimedOut] = useState(false);
  const [feedback, setFeedback] = useState<{
    readonly tone: "success" | "warning" | "danger" | "info";
    readonly title: string;
    readonly message: string;
    readonly showReload?: boolean;
  } | null>(null);

  const disabled = readOnly || isArchived;
  const imagesQueryKey = useMemo(
    () => [...merchantQueryKeys.tenant(tenantId).productDetail(productId), "images"] as const,
    [productId, tenantId],
  );

  const imagesQuery = useQuery({
    queryKey: imagesQueryKey,
    queryFn: ({ signal }) => listProductImages(apiClient, productId, signal),
    enabled: Boolean(tenantId && productId),
  });

  const variantsQuery = useQuery({
    queryKey: [...merchantQueryKeys.tenant(tenantId).productDetail(productId), "variants"] as const,
    queryFn: ({ signal }) => listProductVariants(apiClient, productId, signal),
    enabled: Boolean(tenantId && productId),
  });

  const sortedImages = useMemo(
    () => sortProductImages(imagesQuery.data?.items ?? []),
    [imagesQuery.data?.items],
  );
  const primaryImageId = useMemo(() => getPrimaryPublishedImageId(sortedImages), [sortedImages]);
  const variants = useMemo(() => variantsQuery.data?.items ?? [], [variantsQuery.data?.items]);
  const variantSkuById = useMemo(() => {
    const map = new Map<string, string>();
    for (const v of variants) {
      if (v.id && v.sku) map.set(v.id, v.sku);
    }
    return map;
  }, [variants]);

  const hasPendingScan = useMemo(
    () => sortedImages.some((img) => getMediaStatusMeta(img.status).isPending),
    [sortedImages],
  );

  const revokePreview = useCallback(() => {
    if (previewUrlRef.current) {
      URL.revokeObjectURL(previewUrlRef.current);
      previewUrlRef.current = null;
    }
    setLocalPreviewUrl(null);
  }, []);

  // Revoke object URLs and abort cancellable uploads on unmount / key change
  useEffect(() => {
    return () => {
      uploadAbortRef.current?.abort();
      if (previewUrlRef.current) {
        URL.revokeObjectURL(previewUrlRef.current);
        previewUrlRef.current = null;
      }
    };
  }, []);

  // Report dirty state when upload draft or row metadata edit is active
  const uploadDraftDirty = Boolean(selectedFile || altText.trim().length > 0);
  const isDirty = uploadDraftDirty || editDraft !== null;
  useEffect(() => {
    onDirtyChange?.(isDirty);
  }, [isDirty, onDirtyChange]);

  // Bounded polling while any image is QUARANTINED or SCANNING; stops cleanly on terminal/unmount/timeout
  useEffect(() => {
    if (!hasPendingScan || pollTimedOut) {
      return;
    }
    if (pollAttempts >= MEDIA_MAX_POLL_ATTEMPTS) {
      const id = window.setTimeout(() => setPollTimedOut(true), 0);
      return () => window.clearTimeout(id);
    }
    const timer = window.setTimeout(() => {
      setPollAttempts((prev) => prev + 1);
      void imagesQuery.refetch();
    }, MEDIA_POLL_INTERVAL_MS);
    return () => window.clearTimeout(timer);
  }, [hasPendingScan, imagesQuery, pollAttempts, pollTimedOut]);

  function clearSelectedFile() {
    revokePreview();
    setSelectedFile(null);
    setSelectedMime(null);
    setFileError(null);
    if (fileInputRef.current) {
      fileInputRef.current.value = "";
    }
  }

  function handleFileChosen(file: File | null) {
    if (disabled || inFlightUploadRef.current) return;
    setUploadPhase({ kind: "idle" });
    setFeedback(null);
    revokePreview();
    setSelectedFile(null);
    setSelectedMime(null);
    setFileError(null);
    if (!file) return;

    const validation = validateSelectedImageFile(file);
    if (!validation.ok) {
      setFileError(validation.error);
      if (fileInputRef.current) fileInputRef.current.value = "";
      return;
    }
    setSelectedFile(file);
    setSelectedMime(validation.contentType);
    if (typeof URL.createObjectURL === "function") {
      const nextUrl = URL.createObjectURL(file);
      previewUrlRef.current = nextUrl;
      setLocalPreviewUrl(nextUrl);
    }
  }

  async function handleStartUpload() {
    if (disabled || inFlightUploadRef.current || !selectedFile || !selectedMime) return;
    const trimmedAlt = altText.trim();
    if (!trimmedAlt || trimmedAlt.length > MAX_IMAGE_ALT_TEXT_LENGTH) {
      setFeedback({
        tone: "danger",
        title: "Alt text required",
        message: `Enter descriptive alt text (1–${MAX_IMAGE_ALT_TEXT_LENGTH} characters) before uploading.`,
      });
      return;
    }

    const nextSortOrder =
      sortedImages.length > 0 ? Math.max(...sortedImages.map((img) => img.sortOrder ?? 0)) + 1 : 0;

    inFlightUploadRef.current = true;
    const scope = captureRequestScope();
    const release = beginPendingMutation(tenantId);
    const controller = new AbortController();
    uploadAbortRef.current = controller;
    setFeedback(null);
    setUploadPhase({ kind: "authorizing" });

    let uploadStarted = false;
    try {
      const authRes = await initiateMediaUpload(
        apiClient,
        {
          productId,
          ...(selectedVariantId ? { variantId: selectedVariantId } : {}),
          contentType: selectedMime,
          sizeBytes: selectedFile.size,
          altText: trimmedAlt,
          sortOrder: nextSortOrder,
        },
        controller.signal,
      );
      if (!isScopeCurrent(scope)) return;

      if (!authRes.mediaId || !authRes.uploadAuthorization) {
        setUploadPhase({
          kind: "error",
          message: "Backend returned an incomplete upload authorization.",
        });
        return;
      }

      uploadStarted = true;
      setUploadPhase({ kind: "uploading", percent: 0 });
      await uploadFileToPresignedPost(authRes.uploadAuthorization, selectedFile, {
        signal: controller.signal,
        onProgress: (percent) => {
          if (isScopeCurrent(scope)) {
            setUploadPhase({ kind: "uploading", percent });
          }
        },
      });
      if (!isScopeCurrent(scope)) return;

      setUploadPhase({ kind: "completing" });
      await completeMediaUpload(
        apiClient,
        authRes.mediaId,
        authRes.version ?? 1,
        controller.signal,
      );
      if (!isScopeCurrent(scope)) return;

      clearSelectedFile();
      setAltText("");
      setSelectedVariantId("");
      setPollAttempts(0);
      setPollTimedOut(false);
      setUploadPhase({ kind: "queued", mediaId: authRes.mediaId });
      await queryClient.invalidateQueries({ queryKey: imagesQueryKey });
    } catch (err) {
      if (!isScopeCurrent(scope)) return;
      if (isMediaEntitlementBlockedError(err)) {
        // Keep selected file, alt text, and variant selection intact so user does not lose input
        setUploadPhase({
          kind: "entitlement_blocked",
          message:
            "POST /api/v1/merchant/media/uploads is blocked by FailClosedEntitlementChecker (max_storage_mb) until Phase 10E runtime billing and storage counters are enabled. Existing product images remain viewable and editable.",
        });
        return;
      }
      if (err instanceof PresignedUploadError) {
        if (err.code === "ABORTED" || err.code === "NETWORK_ERROR") {
          setUploadPhase({
            kind: err.bytesStarted || uploadStarted ? "uncertain" : "error",
            message: err.message,
          });
          return;
        }
        setUploadPhase({ kind: "error", message: err.message });
        return;
      }
      if (controller.signal.aborted) {
        setUploadPhase({
          kind: uploadStarted ? "uncertain" : "error",
          message: uploadStarted
            ? "Upload was canceled after transfer began. Check the gallery list before retrying to avoid duplicate uploads."
            : "Upload canceled before authorization completed.",
        });
        return;
      }
      setUploadPhase({
        kind: "error",
        message: getMerchantErrorMessage(err),
      });
    } finally {
      uploadAbortRef.current = null;
      inFlightUploadRef.current = false;
      release();
    }
  }

  function startRowEdit(img: ProductImageResponse) {
    if (disabled || !img.id || img.status === "REJECTED") return;
    setEditingId(img.id);
    setEditDraft({
      altText: img.altText ?? "",
      variantId: img.variantId ?? "",
    });
    setFeedback(null);
  }

  function cancelRowEdit() {
    setEditingId(null);
    setEditDraft(null);
  }

  async function handleSaveRowEdit(img: ProductImageResponse) {
    if (disabled || !img.id || !editDraft || typeof img.version !== "number") return;
    const trimmedAlt = editDraft.altText.trim();
    if (!trimmedAlt || trimmedAlt.length > MAX_IMAGE_ALT_TEXT_LENGTH) {
      setFeedback({
        tone: "danger",
        title: "Invalid alt text",
        message: `Alt text is required (1–${MAX_IMAGE_ALT_TEXT_LENGTH} characters).`,
      });
      return;
    }

    const scope = captureRequestScope();
    const release = beginPendingMutation(tenantId);
    setMutatingId(img.id);
    setFeedback(null);
    try {
      const clearVariant = Boolean(img.variantId && !editDraft.variantId);
      await updateProductImage(apiClient, productId, img.id, img.version, {
        altText: trimmedAlt,
        ...(clearVariant
          ? { clearVariant: true }
          : editDraft.variantId
            ? { variantId: editDraft.variantId }
            : {}),
      });
      if (!isScopeCurrent(scope)) return;
      cancelRowEdit();
      await queryClient.invalidateQueries({ queryKey: imagesQueryKey });
      setFeedback({
        tone: "success",
        title: "Image metadata saved",
        message: "Updated alt text and variant association.",
      });
    } catch (err) {
      if (!isScopeCurrent(scope)) return;
      if (isMerchantApiError(err) && err.kind === "PRECONDITION_FAILED") {
        setFeedback({
          tone: "warning",
          title: "Image was updated elsewhere",
          message: "Reload the latest image list before saving your changes.",
          showReload: true,
        });
        return;
      }
      setFeedback({
        tone: "danger",
        title: "Unable to update image",
        message: getMerchantErrorMessage(err),
      });
    } finally {
      release();
      setMutatingId(null);
    }
  }

  async function handleMoveImage(index: number, direction: -1 | 1) {
    if (disabled || mutatingId) return;
    const targetIdx = index + direction;
    if (targetIdx < 0 || targetIdx >= sortedImages.length) return;
    const current = sortedImages[index]!;
    const neighbor = sortedImages[targetIdx]!;
    if (
      !current.id ||
      !neighbor.id ||
      typeof current.version !== "number" ||
      typeof neighbor.version !== "number" ||
      current.status === "REJECTED" ||
      neighbor.status === "REJECTED"
    ) {
      return;
    }

    // Assign deterministic distinct sort orders matching the new positions
    const newCurrentOrder =
      neighbor.sortOrder === current.sortOrder ? targetIdx : (neighbor.sortOrder ?? targetIdx);
    const newNeighborOrder =
      neighbor.sortOrder === current.sortOrder ? index : (current.sortOrder ?? index);

    const scope = captureRequestScope();
    const release = beginPendingMutation(tenantId);
    setMutatingId(current.id);
    setFeedback(null);
    let firstSucceeded = false;
    try {
      await updateProductImage(apiClient, productId, current.id, current.version, {
        sortOrder: newCurrentOrder,
      });
      firstSucceeded = true;
      if (!isScopeCurrent(scope)) return;

      await updateProductImage(apiClient, productId, neighbor.id, neighbor.version, {
        sortOrder: newNeighborOrder,
      });
      if (!isScopeCurrent(scope)) return;

      await queryClient.invalidateQueries({ queryKey: imagesQueryKey });
      setFeedback({
        tone: "success",
        title: "Image order updated",
        message: "First active published image with alt text serves as the primary image.",
      });
    } catch (err) {
      if (!isScopeCurrent(scope)) return;
      await queryClient.invalidateQueries({ queryKey: imagesQueryKey });
      const isConflict = isMerchantApiError(err) && err.kind === "PRECONDITION_FAILED";
      setFeedback({
        tone: isConflict ? "warning" : "danger",
        title: firstSucceeded
          ? "Partial image reorder"
          : isConflict
            ? "Image order conflict"
            : "Unable to reorder images",
        message: firstSucceeded
          ? `The first image sort order updated, but updating the adjacent image failed (${getMerchantErrorMessage(err)}). Reloaded the latest list so you can finish ordering accurately.`
          : getMerchantErrorMessage(err),
        showReload: isConflict || firstSucceeded,
      });
    } finally {
      release();
      setMutatingId(null);
    }
  }

  async function handleSetImageActive(img: ProductImageResponse, nextActive: boolean) {
    if (disabled || !img.id || typeof img.version !== "number" || img.status === "REJECTED") return;
    const scope = captureRequestScope();
    const release = beginPendingMutation(tenantId);
    setMutatingId(img.id);
    setFeedback(null);
    try {
      await updateProductImage(apiClient, productId, img.id, img.version, { active: nextActive });
      if (!isScopeCurrent(scope)) return;
      setDeactivateTarget(null);
      await queryClient.invalidateQueries({ queryKey: imagesQueryKey });
      setFeedback({
        tone: "success",
        title: nextActive ? "Image restored" : "Image hidden from gallery",
        message: nextActive
          ? "This image is active in the product gallery again."
          : "Historical media record is preserved and excluded from storefront display.",
      });
    } catch (err) {
      if (!isScopeCurrent(scope)) return;
      setDeactivateTarget(null);
      const isConflict = isMerchantApiError(err) && err.kind === "PRECONDITION_FAILED";
      setFeedback({
        tone: isConflict ? "warning" : "danger",
        title: isConflict
          ? "Image was updated elsewhere"
          : nextActive
            ? "Unable to restore image"
            : "Cannot hide image",
        message: getMerchantErrorMessage(err),
        showReload: isConflict,
      });
    } finally {
      release();
      setMutatingId(null);
    }
  }

  const isUploading =
    uploadPhase.kind === "authorizing" ||
    uploadPhase.kind === "uploading" ||
    uploadPhase.kind === "completing";

  return (
    <div className="space-y-6">
      {feedback ? (
        <Alert
          tone={feedback.tone}
          title={feedback.title}
          action={
            feedback.showReload ? (
              <Button
                variant="outline"
                size="sm"
                onClick={() => {
                  setFeedback(null);
                  cancelRowEdit();
                  setPollAttempts(0);
                  setPollTimedOut(false);
                  void imagesQuery.refetch();
                }}
              >
                Reload latest
              </Button>
            ) : (
              <Button variant="ghost" size="sm" onClick={() => setFeedback(null)}>
                Dismiss
              </Button>
            )
          }
        >
          {feedback.message}
        </Alert>
      ) : null}

      {!disabled ? (
        <SurfaceCard
          title="Upload product image"
          description="Accepted formats: JPEG (.jpg/.jpeg) and PNG (.png), up to 10 MB each. SVG and unverified formats are rejected. Every uploaded image passes through private quarantine, ClamAV scanning, and EXIF-stripping re-encoding before publication."
        >
          <div className="space-y-4">
            <Alert tone="info" title="Storage entitlement notice">
              New uploads call{" "}
              <code className="[overflow-wrap:anywhere]">POST /api/v1/merchant/media/uploads</code>,
              which currently fails closed (<code>403</code>) under{" "}
              <code className="[overflow-wrap:anywhere]">FailClosedEntitlementChecker</code> (
              <code>max_storage_mb</code>) until Phase 10E enables runtime storage usage counters.
              Existing image metadata and ordering remain editable below.
            </Alert>

            {uploadPhase.kind === "entitlement_blocked" ? (
              <Alert
                tone="warning"
                title="Upload blocked by entitlement policy"
                className="[overflow-wrap:anywhere]"
              >
                {uploadPhase.message}
              </Alert>
            ) : uploadPhase.kind === "uncertain" ? (
              <Alert tone="warning" title="Upload outcome uncertain">
                {uploadPhase.message}
              </Alert>
            ) : uploadPhase.kind === "error" ? (
              <Alert tone="danger" title="Upload failed">
                {uploadPhase.message}
              </Alert>
            ) : uploadPhase.kind === "queued" ? (
              <Alert tone="info" title="Upload queued for malware scanning">
                File transferred and staged in quarantine. It will not publish until ClamAV and
                sanitization complete.
              </Alert>
            ) : null}

            <div
              onDragOver={(e) => {
                e.preventDefault();
                if (!isUploading) setDragActive(true);
              }}
              onDragLeave={() => setDragActive(false)}
              onDrop={(e) => {
                e.preventDefault();
                setDragActive(false);
                if (!isUploading) {
                  handleFileChosen(e.dataTransfer.files?.[0] ?? null);
                }
              }}
              className={`rounded-[8px] border border-dashed p-5 text-center transition-colors ${
                dragActive
                  ? "border-accent bg-surface-subtle"
                  : "border-border-strong bg-surface-subtle/40"
              }`}
            >
              <label htmlFor="product-media-file-input" className="sr-only">
                Product image file (JPEG or PNG, max 10 MB)
              </label>
              <input
                ref={fileInputRef}
                id="product-media-file-input"
                type="file"
                accept="image/jpeg,image/png"
                className="sr-only"
                disabled={isUploading}
                onChange={(e) => handleFileChosen(e.target.files?.[0] ?? null)}
              />
              <div className="mx-auto flex max-w-md flex-col items-center gap-2">
                <Upload className="h-5 w-5 text-ink-muted" aria-hidden="true" />
                <p className="text-sm font-medium text-ink">
                  Drag and drop a JPEG or PNG image here
                </p>
                <p className="text-xs text-ink-muted">Maximum 10 MB · Max 4096 × 4096 px</p>
                <Button
                  type="button"
                  variant="outline"
                  size="sm"
                  disabled={isUploading}
                  onClick={() => fileInputRef.current?.click()}
                >
                  Choose image file
                </Button>
              </div>
            </div>

            {fileError ? (
              <Alert tone="danger" title="File rejected">
                {fileError}
              </Alert>
            ) : null}

            {selectedFile ? (
              <div className="flex flex-wrap items-start gap-4 rounded-[8px] border border-border bg-surface p-4">
                {localPreviewUrl ? (
                  <img
                    src={localPreviewUrl}
                    alt={altText.trim() || `Local preview of ${selectedFile.name}`}
                    className="h-24 w-20 rounded-[6px] border border-border object-cover"
                  />
                ) : (
                  <div className="flex h-24 w-20 items-center justify-center rounded-[6px] border border-border bg-surface-subtle text-ink-muted">
                    <ImageIcon className="h-5 w-5" aria-hidden="true" />
                  </div>
                )}
                <div className="min-w-0 flex-1 space-y-1 text-sm">
                  <p className="truncate font-medium text-ink">{selectedFile.name}</p>
                  <p className="text-xs text-ink-muted">
                    {selectedMime} · {formatMediaBytes(selectedFile.size)} · Local preview only (not
                    yet scanned or published)
                  </p>
                  {uploadPhase.kind === "authorizing" ? (
                    <p className="text-xs text-ink-muted" role="status">
                      Requesting upload authorization…
                    </p>
                  ) : uploadPhase.kind === "uploading" ? (
                    <div className="space-y-1 pt-1" role="status" aria-live="polite">
                      <div className="h-2 w-full overflow-hidden rounded-full bg-surface-subtle">
                        <div
                          className="h-full bg-accent transition-[width]"
                          style={{ width: `${uploadPhase.percent}%` }}
                        />
                      </div>
                      <p className="text-xs text-ink-muted">
                        Uploading to quarantine… {uploadPhase.percent}%
                      </p>
                    </div>
                  ) : uploadPhase.kind === "completing" ? (
                    <p className="text-xs text-ink-muted" role="status">
                      Finalizing upload and queueing ClamAV scan…
                    </p>
                  ) : null}
                </div>
                <Button
                  type="button"
                  variant="ghost"
                  size="sm"
                  aria-label="Clear selected image"
                  disabled={isUploading}
                  onClick={clearSelectedFile}
                >
                  <X className="h-4 w-4" aria-hidden="true" />
                </Button>
              </div>
            ) : null}

            <div className="grid gap-3 sm:grid-cols-2">
              <Field
                label="Alt text"
                required
                description="Required descriptive text for shopper accessibility and publication readiness."
              >
                <Input
                  value={altText}
                  maxLength={MAX_IMAGE_ALT_TEXT_LENGTH}
                  disabled={isUploading}
                  onChange={(e) => setAltText(e.target.value)}
                  placeholder="e.g., Front studio view of product on neutral background"
                />
              </Field>
              <Field
                label="Variant association (optional)"
                description="Leave blank to associate with all variants."
              >
                <Select
                  value={selectedVariantId}
                  disabled={isUploading}
                  onChange={(e) => setSelectedVariantId(e.target.value)}
                >
                  <option value="">All variants</option>
                  {variants
                    .filter((v) => v.id && v.active)
                    .map((v) => (
                      <option key={v.id} value={v.id}>
                        {v.sku}
                      </option>
                    ))}
                </Select>
              </Field>
            </div>

            <div className="flex flex-wrap items-center justify-end gap-2">
              {isUploading ? (
                <Button
                  type="button"
                  variant="outline"
                  size="sm"
                  onClick={() => uploadAbortRef.current?.abort()}
                >
                  Cancel upload
                </Button>
              ) : null}
              <Button
                type="button"
                variant="primary"
                size="sm"
                loading={isUploading}
                disabled={!selectedFile || !altText.trim() || isUploading}
                onClick={() => void handleStartUpload()}
              >
                Upload image
              </Button>
            </div>
          </div>
        </SurfaceCard>
      ) : null}

      <SurfaceCard
        title={`Product gallery (${sortedImages.length})`}
        description="Images are ordered by sort order ascending. The first active Published image with alt text acts as the primary storefront image. Removal deactivates the record without deleting historical references."
        headerAction={
          <Button
            type="button"
            variant="outline"
            size="sm"
            onClick={() => {
              setPollAttempts(0);
              setPollTimedOut(false);
              void imagesQuery.refetch();
            }}
          >
            <RefreshCw className="h-3.5 w-3.5" aria-hidden="true" />
            Refresh
          </Button>
        }
      >
        <div className="space-y-4">
          {pollTimedOut && hasPendingScan ? (
            <Alert tone="warning" title="Scan status still pending">
              Automatic polling stopped after {MEDIA_MAX_POLL_ATTEMPTS} checks. Pending images are
              never marked clean until the backend confirms ClamAV verification. Click Refresh to
              check again.
            </Alert>
          ) : null}

          <Alert tone="info" title="Preview delivery boundary">
            Sanitized derivatives are served exclusively through the HMAC-signed storefront media
            route (
            <code className="[overflow-wrap:anywhere]">
              /api/v1/storefront/media/&#123;mediaId&#125;
            </code>
            ). Quarantined, scanning, and rejected files are never exposed as image previews, and a
            merchant-origin binary preview endpoint is not currently exposed.
          </Alert>

          {imagesQuery.isLoading ? (
            <div className="space-y-3" aria-busy="true">
              <Skeleton className="h-28 w-full" />
              <Skeleton className="h-28 w-full" />
            </div>
          ) : imagesQuery.isError ? (
            <ErrorState
              title="Unable to load product images"
              description={getMerchantErrorMessage(imagesQuery.error)}
              action={
                <Button variant="outline" size="sm" onClick={() => void imagesQuery.refetch()}>
                  Retry
                </Button>
              }
            />
          ) : sortedImages.length === 0 ? (
            <EmptyState
              title="No product images yet"
              description={
                productStatus === "PUBLISHED"
                  ? "This published product reports zero images."
                  : "Upload at least one approved safe image with descriptive alt text before publishing."
              }
            />
          ) : (
            <div className="space-y-3">
              {sortedImages.map((img, idx) => {
                const imgId = img.id ?? `img-${idx}`;
                const meta = getMediaStatusMeta(img.status);
                const isPrimary = Boolean(img.id && img.id === primaryImageId);
                const isRejected = img.status === "REJECTED";
                const isEditing = editingId === imgId && editDraft !== null;
                const rowBusy = mutatingId === imgId;
                const prevRow = idx > 0 ? sortedImages[idx - 1] : undefined;
                const nextRow = idx < sortedImages.length - 1 ? sortedImages[idx + 1] : undefined;
                const canMoveUp =
                  !disabled && !isRejected && Boolean(prevRow) && prevRow?.status !== "REJECTED";
                const canMoveDown =
                  !disabled && !isRejected && Boolean(nextRow) && nextRow?.status !== "REJECTED";

                return (
                  <div
                    key={imgId}
                    className={`rounded-[8px] border p-4 ${
                      isRejected
                        ? "border-danger/40 bg-danger-subtle/20"
                        : "border-border bg-surface"
                    }`}
                  >
                    <div className="flex flex-wrap items-start gap-4">
                      <div
                        className="flex aspect-[4/5] w-20 shrink-0 flex-col items-center justify-center rounded-[6px] border border-border bg-surface-subtle p-1 text-center text-[11px] text-ink-muted"
                        aria-label={`${meta.label} image placeholder`}
                      >
                        {img.status === "PUBLISHED" ? (
                          <ShieldCheck className="mb-1 h-5 w-5 text-success" aria-hidden="true" />
                        ) : isRejected ? (
                          <ShieldAlert className="mb-1 h-5 w-5 text-danger" aria-hidden="true" />
                        ) : (
                          <ImageIcon className="mb-1 h-5 w-5 text-ink-subtle" aria-hidden="true" />
                        )}
                        <span className="leading-tight">
                          {img.status === "PUBLISHED"
                            ? img.derivativeWidth && img.derivativeHeight
                              ? `${img.derivativeWidth}×${img.derivativeHeight}`
                              : "Ready"
                            : isRejected
                              ? "Blocked"
                              : "Pending"}
                        </span>
                      </div>

                      <div className="min-w-0 flex-1 space-y-2">
                        <div className="flex flex-wrap items-center gap-2">
                          <span className="font-mono text-xs text-ink-muted">
                            Order {img.sortOrder ?? idx}
                          </span>
                          <Badge tone={meta.tone}>{meta.label}</Badge>
                          {isPrimary ? <Badge tone="success">Primary</Badge> : null}
                          {!img.active && !isRejected ? <Badge tone="warning">Hidden</Badge> : null}
                          <Badge tone="neutral">v{img.version ?? 1}</Badge>
                        </div>

                        {isEditing ? (
                          <div className="grid gap-3 pt-1 sm:grid-cols-2">
                            <Field label="Edit alt text" required>
                              <Input
                                value={editDraft.altText}
                                maxLength={MAX_IMAGE_ALT_TEXT_LENGTH}
                                disabled={rowBusy}
                                onChange={(e) =>
                                  setEditDraft((prev) =>
                                    prev ? { ...prev, altText: e.target.value } : prev,
                                  )
                                }
                              />
                            </Field>
                            <Field label="Edit variant link">
                              <Select
                                value={editDraft.variantId}
                                disabled={rowBusy}
                                onChange={(e) =>
                                  setEditDraft((prev) =>
                                    prev ? { ...prev, variantId: e.target.value } : prev,
                                  )
                                }
                              >
                                <option value="">All variants</option>
                                {variants
                                  .filter((v) => v.id)
                                  .map((v) => (
                                    <option key={v.id} value={v.id}>
                                      {v.sku}
                                    </option>
                                  ))}
                              </Select>
                            </Field>
                            <div className="flex flex-wrap gap-2 sm:col-span-2">
                              <Button
                                type="button"
                                variant="primary"
                                size="sm"
                                loading={rowBusy}
                                onClick={() => void handleSaveRowEdit(img)}
                              >
                                Save image
                              </Button>
                              <Button
                                type="button"
                                variant="outline"
                                size="sm"
                                disabled={rowBusy}
                                onClick={cancelRowEdit}
                              >
                                Cancel
                              </Button>
                            </div>
                          </div>
                        ) : (
                          <>
                            <p className="break-words text-sm font-medium text-ink">
                              {img.altText || "No alt text"}
                            </p>
                            <p className="text-xs text-ink-muted">{meta.description}</p>
                            <p className="break-words font-mono text-xs text-ink-muted [overflow-wrap:anywhere]">
                              {img.verifiedContentType ?? img.expectedContentType ?? "unknown"} ·{" "}
                              {formatMediaBytes(img.verifiedSizeBytes ?? img.expectedSizeBytes)}
                              {img.checksum ? ` · sha256:${img.checksum.slice(0, 12)}` : ""}
                              {img.variantId
                                ? ` · SKU: ${variantSkuById.get(img.variantId) ?? "linked variant"}`
                                : ""}
                            </p>
                          </>
                        )}

                        {isRejected ? (
                          <Alert tone="danger" title="Media rejected by verification pipeline">
                            {img.rejectionReason ||
                              "This upload failed malware scanning or safe image re-encoding and cannot be edited or published."}
                          </Alert>
                        ) : null}
                      </div>

                      {!disabled && !isRejected && !isEditing ? (
                        <div className="flex flex-wrap items-center gap-1">
                          <Button
                            type="button"
                            variant="ghost"
                            size="sm"
                            aria-label={`Move image ${idx + 1} up`}
                            disabled={!canMoveUp || Boolean(mutatingId)}
                            onClick={() => void handleMoveImage(idx, -1)}
                          >
                            <ArrowUp className="h-4 w-4" aria-hidden="true" />
                          </Button>
                          <Button
                            type="button"
                            variant="ghost"
                            size="sm"
                            aria-label={`Move image ${idx + 1} down`}
                            disabled={!canMoveDown || Boolean(mutatingId)}
                            onClick={() => void handleMoveImage(idx, 1)}
                          >
                            <ArrowDown className="h-4 w-4" aria-hidden="true" />
                          </Button>
                          <Button
                            type="button"
                            variant="outline"
                            size="sm"
                            disabled={Boolean(mutatingId)}
                            onClick={() => startRowEdit(img)}
                          >
                            Edit
                          </Button>
                          {img.active ? (
                            <Button
                              type="button"
                              variant="outline"
                              size="sm"
                              disabled={Boolean(mutatingId)}
                              onClick={() => setDeactivateTarget(img)}
                            >
                              <EyeOff className="h-3.5 w-3.5" aria-hidden="true" />
                              Hide
                            </Button>
                          ) : (
                            <Button
                              type="button"
                              variant="outline"
                              size="sm"
                              loading={rowBusy}
                              disabled={Boolean(mutatingId)}
                              onClick={() => void handleSetImageActive(img, true)}
                            >
                              <RotateCcw className="h-3.5 w-3.5" aria-hidden="true" />
                              Restore
                            </Button>
                          )}
                        </div>
                      ) : null}
                    </div>
                  </div>
                );
              })}
            </div>
          )}
        </div>
      </SurfaceCard>

      <ConfirmDialog
        open={deactivateTarget !== null}
        onClose={() => {
          if (!mutatingId) setDeactivateTarget(null);
        }}
        onConfirm={() => {
          if (deactivateTarget) {
            void handleSetImageActive(deactivateTarget, false);
          }
        }}
        title="Hide product image?"
        description={
          productStatus === "PUBLISHED"
            ? "This image will be hidden from the storefront while preserving its historical record. Published products must retain at least one approved active image with alt text."
            : "This image will be marked inactive and hidden from the storefront gallery while preserving its historical record."
        }
        confirmLabel="Hide image"
        destructive
        loading={Boolean(mutatingId)}
      />
    </div>
  );
}
