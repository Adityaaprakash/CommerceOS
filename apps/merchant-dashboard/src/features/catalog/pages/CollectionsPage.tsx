import { type FormEvent, useMemo, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { ArrowDown, ArrowUp, Plus, Trash2 } from "lucide-react";
import type { CollectionProductItemDto, ProductStatus } from "@commerceos/api-client";
import {
  Alert,
  Badge,
  Button,
  Dialog,
  EmptyState,
  ErrorState,
  Field,
  Input,
  Select,
  Skeleton,
  Textarea,
} from "@commerceos/ui";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { ConfirmDialog } from "../../../components/feedback/ConfirmDialog";
import { PageHeader } from "../../../components/layout/PagePrimitives";
import {
  DataTableContainer,
  DataTableEmptyRow,
  DataTableHeaderCell,
  DataTableLoadingRows,
  DataTableToolbar,
} from "../../../components/tables/DataTable";
import { getMerchantErrorMessage, isMerchantApiError } from "../../../lib/api/errors";
import { merchantQueryKeys } from "../../../lib/query/query-keys";
import { createPermissionEvaluator } from "../../permissions/permissions";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import { listCatalogProducts } from "../api/catalog-api";
import {
  archiveCatalogCollection,
  type CatalogCollectionStatus,
  createCatalogCollection,
  getCatalogCollection,
  listCatalogCollections,
  publishCatalogCollection,
  replaceCollectionProducts,
  updateCatalogCollection,
} from "../api/collections-api";
import { formatCatalogTimestamp } from "../catalog-format";
import { ProductStatusBadge } from "../components/ProductStatusBadge";
import { slugifyCatalogTitle } from "../validation/catalog-validation";
import { MAX_COLLECTION_PRODUCTS } from "../validation/size-guide-validation";

const STATUS_FILTER_OPTIONS: readonly {
  readonly value: "" | CatalogCollectionStatus;
  readonly label: string;
}[] = [
  { value: "", label: "All statuses" },
  { value: "DRAFT", label: "Draft" },
  { value: "PUBLISHED", label: "Published" },
  { value: "ARCHIVED", label: "Archived" },
];

export function CollectionsPage() {
  const { apiClient } = useMerchantRuntime();
  const { status: workspaceStatus, activeTenantId, activeWorkspace } = useMerchantWorkspace();
  const tenantId = activeTenantId ?? "";
  const evaluator = createPermissionEvaluator(activeWorkspace, workspaceStatus === "ready");
  const canWrite = evaluator.hasPermission("CATALOG_WRITE");

  const [statusFilter, setStatusFilter] = useState<"" | CatalogCollectionStatus>("");
  const [pageSize, setPageSize] = useState(20);
  const [cursorStack, setCursorStack] = useState<readonly (string | undefined)[]>([undefined]);
  const [loadedSearch, setLoadedSearch] = useState("");
  const [dialogTarget, setDialogTarget] = useState<
    { readonly mode: "create" } | { readonly mode: "edit"; readonly id: string } | null
  >(null);

  const currentCursor = cursorStack[cursorStack.length - 1];
  const listQuery = useQuery({
    queryKey: [
      ...merchantQueryKeys.tenant(tenantId).all,
      "collections",
      "list",
      statusFilter || "ALL",
      pageSize,
      currentCursor ?? "FIRST",
    ] as const,
    queryFn: ({ signal }) =>
      listCatalogCollections(
        apiClient,
        {
          ...(statusFilter ? { status: statusFilter } : {}),
          ...(currentCursor ? { cursor: currentCursor } : {}),
          limit: pageSize,
        },
        signal,
      ),
    enabled: Boolean(tenantId),
  });

  const rawItems = useMemo(() => listQuery.data?.items ?? [], [listQuery.data?.items]);
  const filteredItems = useMemo(() => {
    const q = loadedSearch.trim().toLowerCase();
    if (!q) return rawItems;
    return rawItems.filter(
      (c) => (c.title ?? "").toLowerCase().includes(q) || (c.slug ?? "").toLowerCase().includes(q),
    );
  }, [loadedSearch, rawItems]);

  const isInvalidCursor =
    listQuery.isError &&
    isMerchantApiError(listQuery.error) &&
    currentCursor !== undefined &&
    (listQuery.error.status === 400 || listQuery.error.status === 422);

  return (
    <div className="space-y-6">
      <PageHeader
        title="Collections"
        description="Manually curated ordered collections. Draft and archived products never appear publicly even if assigned to a published collection."
        breadcrumbs={[{ label: "Overview", to: "/" }, { label: "Collections" }]}
        actions={
          canWrite ? (
            <Button variant="primary" size="md" onClick={() => setDialogTarget({ mode: "create" })}>
              <Plus className="h-4 w-4" aria-hidden="true" />
              New collection
            </Button>
          ) : null
        }
      />

      {isInvalidCursor ? (
        <Alert
          tone="warning"
          title="Pagination cursor expired"
          action={
            <Button variant="outline" size="sm" onClick={() => setCursorStack([undefined])}>
              Reset to first page
            </Button>
          }
        >
          Reset to the first page to continue browsing collections.
        </Alert>
      ) : listQuery.isError ? (
        <ErrorState
          title="Unable to load collections"
          description={getMerchantErrorMessage(listQuery.error)}
          action={
            <Button variant="outline" size="sm" onClick={() => void listQuery.refetch()}>
              Retry
            </Button>
          }
        />
      ) : (
        <DataTableContainer
          caption="Merchant workspace collections (member counts are not included on summary endpoint)"
          toolbar={
            <DataTableToolbar
              searchValue={loadedSearch}
              onSearchChange={setLoadedSearch}
              searchLabel="Filter collections on loaded page"
              searchPlaceholder="Filter title or slug on this page…"
              filterSlot={
                <div className="flex flex-wrap items-center gap-2">
                  <label htmlFor="collections-status-filter" className="sr-only">
                    Filter by status
                  </label>
                  <Select
                    id="collections-status-filter"
                    className="min-h-10 w-auto min-w-[140px]"
                    value={statusFilter}
                    onChange={(e) => {
                      setStatusFilter(e.target.value as "" | CatalogCollectionStatus);
                      setCursorStack([undefined]);
                    }}
                  >
                    {STATUS_FILTER_OPTIONS.map((opt) => (
                      <option key={opt.value} value={opt.value}>
                        {opt.label}
                      </option>
                    ))}
                  </Select>
                  <label htmlFor="collections-page-size" className="sr-only">
                    Page size
                  </label>
                  <Select
                    id="collections-page-size"
                    className="min-h-10 w-auto min-w-[96px]"
                    value={String(pageSize)}
                    onChange={(e) => {
                      setPageSize(Number.parseInt(e.target.value, 10));
                      setCursorStack([undefined]);
                    }}
                  >
                    <option value="10">10 / page</option>
                    <option value="20">20 / page</option>
                    <option value="50">50 / page</option>
                  </Select>
                </div>
              }
            />
          }
          pagination={{
            hasPrevious: cursorStack.length > 1 && !listQuery.isFetching,
            hasNext:
              Boolean(listQuery.data?.hasMore && listQuery.data?.nextCursor) &&
              !listQuery.isFetching,
            onPrevious: () => setCursorStack((prev) => prev.slice(0, -1)),
            onNext: () => {
              const next = listQuery.data?.nextCursor;
              if (next) setCursorStack((prev) => [...prev, next]);
            },
            pageLabel: `Page ${cursorStack.length}`,
          }}
        >
          <thead className="border-b border-border bg-surface-subtle">
            <tr>
              <DataTableHeaderCell>Collection</DataTableHeaderCell>
              <DataTableHeaderCell>Status</DataTableHeaderCell>
              <DataTableHeaderCell>Revision</DataTableHeaderCell>
              <DataTableHeaderCell>Updated</DataTableHeaderCell>
              <DataTableHeaderCell align="right">Actions</DataTableHeaderCell>
            </tr>
          </thead>
          {listQuery.isLoading ? (
            <DataTableLoadingRows columns={5} rows={4} />
          ) : filteredItems.length === 0 ? (
            <DataTableEmptyRow
              colSpan={5}
              title="No collections found"
              description={
                loadedSearch.trim()
                  ? "No collections on this loaded page match your filter."
                  : "Create a draft collection to curate ordered storefront groupings."
              }
            />
          ) : (
            <tbody className="divide-y divide-border bg-surface">
              {filteredItems.map((row) => (
                <tr
                  key={row.id ?? row.slug}
                  className="transition-colors hover:bg-surface-subtle/50"
                >
                  <td className="px-4 py-3">
                    <div className="min-w-0">
                      <p className="truncate font-medium text-ink">{row.title}</p>
                      <p className="truncate font-mono text-xs text-ink-muted">{row.slug}</p>
                    </div>
                  </td>
                  <td className="px-4 py-3">
                    <ProductStatusBadge status={row.status as ProductStatus | undefined} />
                  </td>
                  <td className="px-4 py-3">
                    <span className="cos-tabular text-sm text-ink-muted">r{row.revision ?? 1}</span>
                  </td>
                  <td className="px-4 py-3">
                    <span className="text-xs text-ink-muted">
                      {formatCatalogTimestamp(row.updatedAt)}
                    </span>
                  </td>
                  <td className="px-4 py-3 text-right">
                    <Button
                      variant="outline"
                      size="sm"
                      onClick={() => {
                        if (row.id) setDialogTarget({ mode: "edit", id: row.id });
                      }}
                    >
                      {canWrite && row.status !== "ARCHIVED" ? "Edit" : "View"}
                    </Button>
                  </td>
                </tr>
              ))}
            </tbody>
          )}
        </DataTableContainer>
      )}

      {dialogTarget ? (
        <CollectionEditorDialog
          key={dialogTarget.mode === "create" ? "create" : `${tenantId}:${dialogTarget.id}`}
          mode={dialogTarget.mode}
          collectionId={dialogTarget.mode === "edit" ? dialogTarget.id : undefined}
          tenantId={tenantId}
          readOnly={!canWrite}
          onClose={() => setDialogTarget(null)}
        />
      ) : null}
    </div>
  );
}

interface CollectionEditorDialogProps {
  readonly mode: "create" | "edit";
  readonly collectionId?: string;
  readonly tenantId: string;
  readonly readOnly: boolean;
  readonly onClose: () => void;
}

function CollectionEditorDialog({
  mode,
  collectionId,
  tenantId,
  readOnly,
  onClose,
}: CollectionEditorDialogProps) {
  const { apiClient } = useMerchantRuntime();
  const { captureRequestScope, isScopeCurrent, beginPendingMutation } = useMerchantWorkspace();
  const queryClient = useQueryClient();

  const detailQuery = useQuery({
    queryKey: [
      ...merchantQueryKeys.tenant(tenantId).all,
      "collections",
      "detail",
      collectionId,
    ] as const,
    queryFn: ({ signal }) => getCatalogCollection(apiClient, collectionId!, signal),
    enabled: mode === "edit" && Boolean(tenantId && collectionId),
  });

  const productsQuery = useQuery({
    queryKey: [
      ...merchantQueryKeys.tenant(tenantId).all,
      "collections",
      "candidateProducts",
    ] as const,
    queryFn: ({ signal }) => listCatalogProducts(apiClient, { limit: 100 }, signal),
    enabled: mode === "edit" && Boolean(tenantId) && !readOnly,
  });

  const collection = detailQuery.data;
  const isArchived = collection?.status === "ARCHIVED";
  const isPublished = collection?.status === "PUBLISHED";
  const formDisabled = readOnly || isArchived;

  const [titleDraft, setTitleDraft] = useState<string | null>(null);
  const [slugDraft, setSlugDraft] = useState<string | null>(null);
  const [slugTouched, setSlugTouched] = useState(false);
  const [descriptionDraft, setDescriptionDraft] = useState<string | null>(null);
  const [productsDraft, setProductsDraft] = useState<readonly CollectionProductItemDto[] | null>(
    null,
  );
  const [selectedProductId, setSelectedProductId] = useState("");
  const [productFilter, setProductFilter] = useState("");
  const [saving, setSaving] = useState(false);
  const [confirmAction, setConfirmAction] = useState<"publish" | "archive" | "discard" | null>(
    null,
  );
  const [feedback, setFeedback] = useState<{
    readonly tone: "success" | "warning" | "danger" | "info";
    readonly title: string;
    readonly message: string;
    readonly showReload?: boolean;
  } | null>(null);

  const title = titleDraft ?? collection?.title ?? "";
  const slug = slugDraft ?? collection?.slug ?? "";
  const description = descriptionDraft ?? collection?.description ?? "";
  const serverProducts = useMemo(
    () => [...(collection?.products ?? [])].sort((a, b) => (a.position ?? 0) - (b.position ?? 0)),
    [collection?.products],
  );
  const memberProducts = productsDraft ?? serverProducts;
  const memberIds = useMemo(
    () => new Set(memberProducts.map((p) => p.productId).filter((id): id is string => Boolean(id))),
    [memberProducts],
  );

  const candidateProducts = useMemo(() => {
    const q = productFilter.trim().toLowerCase();
    return (productsQuery.data?.items ?? []).filter(
      (p) =>
        p.id &&
        p.status !== "ARCHIVED" &&
        !memberIds.has(p.id) &&
        (!q ||
          (p.title ?? "").toLowerCase().includes(q) ||
          (p.slug ?? "").toLowerCase().includes(q)),
    );
  }, [memberIds, productFilter, productsQuery.data?.items]);

  const metaDirty = titleDraft !== null || slugDraft !== null || descriptionDraft !== null;
  const isDirty = metaDirty || productsDraft !== null;

  async function refreshCaches(id?: string) {
    await queryClient.invalidateQueries({
      queryKey: [...merchantQueryKeys.tenant(tenantId).all, "collections"],
    });
    if (id) {
      await queryClient.invalidateQueries({
        queryKey: [...merchantQueryKeys.tenant(tenantId).all, "collections", "detail", id],
      });
    }
  }

  function handleRequestClose() {
    if (saving) return;
    if (isDirty) {
      setConfirmAction("discard");
      return;
    }
    onClose();
  }

  async function handleSaveMeta(e: FormEvent) {
    e.preventDefault();
    if (formDisabled || saving) return;
    const trimmedTitle = title.trim();
    const trimmedSlug = slug.trim().toLowerCase();
    if (!trimmedTitle) {
      setFeedback({
        tone: "danger",
        title: "Title required",
        message: "Enter a collection title.",
      });
      return;
    }
    if (!/^[a-z0-9]+(?:-[a-z0-9]+)*$/.test(trimmedSlug) || trimmedSlug.length < 2) {
      setFeedback({
        tone: "danger",
        title: "Invalid slug",
        message: "Use 2–160 lowercase letters, digits, and single hyphens.",
      });
      return;
    }

    const scope = captureRequestScope();
    const release = beginPendingMutation(tenantId);
    setSaving(true);
    setFeedback(null);
    try {
      if (mode === "create") {
        const created = await createCatalogCollection(apiClient, {
          slug: trimmedSlug,
          title: trimmedTitle,
          ...(description.trim() ? { description: description.trim() } : {}),
        });
        if (!isScopeCurrent(scope)) return;
        await refreshCaches(created.id);
        onClose();
      } else if (collection?.id && typeof collection.version === "number") {
        const clearDescription = Boolean(collection.description && !description.trim());
        const updated = await updateCatalogCollection(
          apiClient,
          collection.id,
          collection.version,
          {
            ...(!isPublished ? { slug: trimmedSlug } : {}),
            title: trimmedTitle,
            ...(clearDescription
              ? { clearDescription: true }
              : description.trim()
                ? { description: description.trim() }
                : {}),
          },
        );
        if (!isScopeCurrent(scope)) return;
        setTitleDraft(null);
        setSlugDraft(null);
        setDescriptionDraft(null);
        await refreshCaches(updated.id);
        setFeedback({
          tone: "success",
          title: "Collection saved",
          message: `Saved v${updated.version}.`,
        });
      }
    } catch (err) {
      if (!isScopeCurrent(scope)) return;
      const isConflict = isMerchantApiError(err) && err.kind === "PRECONDITION_FAILED";
      setFeedback({
        tone: isConflict ? "warning" : "danger",
        title: isConflict ? "Collection changed elsewhere" : "Unable to save collection",
        message: getMerchantErrorMessage(err),
        showReload: isConflict,
      });
    } finally {
      release();
      setSaving(false);
    }
  }

  async function handleSaveProducts() {
    if (
      formDisabled ||
      saving ||
      !collection?.id ||
      typeof collection.version !== "number" ||
      !productsDraft
    ) {
      return;
    }
    const scope = captureRequestScope();
    const release = beginPendingMutation(tenantId);
    setSaving(true);
    setFeedback(null);
    try {
      const updated = await replaceCollectionProducts(
        apiClient,
        collection.id,
        collection.version,
        {
          productIds: productsDraft
            .map((p) => p.productId)
            .filter((id): id is string => Boolean(id)),
        },
      );
      if (!isScopeCurrent(scope)) return;
      setProductsDraft(null);
      await refreshCaches(updated.id);
      setFeedback({
        tone: "success",
        title: "Collection products saved",
        message: `Saved ${updated.products?.length ?? 0} ordered product${(updated.products?.length ?? 0) === 1 ? "" : "s"} (v${updated.version}).`,
      });
    } catch (err) {
      if (!isScopeCurrent(scope)) return;
      const isConflict = isMerchantApiError(err) && err.kind === "PRECONDITION_FAILED";
      setFeedback({
        tone: isConflict ? "warning" : "danger",
        title: isConflict ? "Collection changed elsewhere" : "Unable to save product order",
        message: getMerchantErrorMessage(err),
        showReload: isConflict,
      });
    } finally {
      release();
      setSaving(false);
    }
  }

  async function handleLifecycle(action: "publish" | "archive") {
    if (formDisabled || saving || !collection?.id || typeof collection.version !== "number") return;
    const scope = captureRequestScope();
    const release = beginPendingMutation(tenantId);
    setSaving(true);
    setFeedback(null);
    try {
      const updated =
        action === "publish"
          ? await publishCatalogCollection(apiClient, collection.id, collection.version)
          : await archiveCatalogCollection(apiClient, collection.id, collection.version);
      if (!isScopeCurrent(scope)) return;
      setConfirmAction(null);
      await refreshCaches(updated.id);
      setFeedback({
        tone: "success",
        title: action === "publish" ? "Collection published" : "Collection archived",
        message:
          action === "publish"
            ? "Collection is now live for published member products on the storefront."
            : "Collection archived without deleting assigned products.",
      });
    } catch (err) {
      if (!isScopeCurrent(scope)) return;
      setConfirmAction(null);
      setFeedback({
        tone: isMerchantApiError(err) && err.kind === "PRECONDITION_FAILED" ? "warning" : "danger",
        title:
          action === "publish" ? "Unable to publish collection" : "Unable to archive collection",
        message: getMerchantErrorMessage(err),
        showReload: isMerchantApiError(err) && err.kind === "PRECONDITION_FAILED",
      });
    } finally {
      release();
      setSaving(false);
    }
  }

  return (
    <>
      <Dialog
        open
        onClose={handleRequestClose}
        title={mode === "create" ? "New collection" : (collection?.title ?? "Collection")}
        description="Curate manual storefront collections. Only PUBLISHED products assigned to a PUBLISHED collection are visible to shoppers."
        className="max-w-3xl"
        footer={
          <div className="flex flex-wrap items-center justify-between gap-2 w-full">
            <div className="flex flex-wrap gap-2">
              {mode === "edit" && collection && !formDisabled ? (
                <>
                  {collection.status === "DRAFT" ? (
                    <Button
                      variant="outline"
                      size="sm"
                      disabled={saving || isDirty}
                      onClick={() => setConfirmAction("publish")}
                    >
                      Publish
                    </Button>
                  ) : null}
                  <Button
                    variant="outline"
                    size="sm"
                    disabled={saving || isDirty}
                    onClick={() => setConfirmAction("archive")}
                  >
                    Archive
                  </Button>
                </>
              ) : null}
            </div>
            <Button variant="outline" onClick={handleRequestClose} disabled={saving}>
              Close
            </Button>
          </div>
        }
      >
        {mode === "edit" && detailQuery.isLoading ? (
          <div className="space-y-3">
            <Skeleton className="h-12 w-full" />
            <Skeleton className="h-32 w-full" />
          </div>
        ) : mode === "edit" && detailQuery.isError ? (
          <ErrorState
            title="Unable to load collection"
            description={getMerchantErrorMessage(detailQuery.error)}
          />
        ) : (
          <div className="space-y-5">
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
                        setTitleDraft(null);
                        setSlugDraft(null);
                        setDescriptionDraft(null);
                        setProductsDraft(null);
                        void detailQuery.refetch();
                      }}
                    >
                      Reload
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

            <form onSubmit={(e) => void handleSaveMeta(e)} className="space-y-3" noValidate>
              <div className="grid gap-3 sm:grid-cols-2">
                <Field label="Collection title" required>
                  <Input
                    value={title}
                    maxLength={200}
                    disabled={formDisabled || saving}
                    onChange={(e) => {
                      const next = e.target.value;
                      setTitleDraft(next);
                      if (mode === "create" && !slugTouched) {
                        setSlugDraft(slugifyCatalogTitle(next));
                      }
                    }}
                    placeholder="e.g., Monsoon Essentials"
                  />
                </Field>
                <Field
                  label="URL slug"
                  required
                  description={
                    isPublished ? "Locked once published." : "Lowercase letters, digits, hyphens."
                  }
                >
                  <Input
                    value={slug}
                    maxLength={160}
                    disabled={formDisabled || isPublished || saving}
                    onChange={(e) => {
                      setSlugTouched(true);
                      setSlugDraft(e.target.value.toLowerCase());
                    }}
                    placeholder="e.g., monsoon-essentials"
                  />
                </Field>
              </div>
              <Field label="Description">
                <Textarea
                  value={description}
                  maxLength={2000}
                  rows={3}
                  disabled={formDisabled || saving}
                  onChange={(e) => setDescriptionDraft(e.target.value)}
                  placeholder="Optional storefront description…"
                />
              </Field>
              {!formDisabled ? (
                <div className="flex justify-end">
                  <Button type="submit" variant="primary" size="sm" loading={saving}>
                    {mode === "create" ? "Create draft collection" : "Save details"}
                  </Button>
                </div>
              ) : null}
            </form>

            {mode === "edit" && collection ? (
              <div className="space-y-3 border-t border-border pt-4">
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <h3 className="text-sm font-semibold text-ink">
                    Member products ({memberProducts.length} / {MAX_COLLECTION_PRODUCTS})
                  </h3>
                  <ProductStatusBadge status={collection.status as ProductStatus | undefined} />
                </div>

                {!formDisabled ? (
                  <div className="grid gap-2 rounded-[8px] border border-border bg-surface-subtle/50 p-3 sm:grid-cols-[1fr_1.4fr_auto] sm:items-end">
                    <Field label="Search products">
                      <Input
                        value={productFilter}
                        onChange={(e) => setProductFilter(e.target.value)}
                        placeholder="Filter non-archived…"
                      />
                    </Field>
                    <Field label="Add product">
                      <Select
                        value={selectedProductId}
                        onChange={(e) => setSelectedProductId(e.target.value)}
                        disabled={candidateProducts.length === 0 || saving}
                      >
                        <option value="">
                          {candidateProducts.length === 0
                            ? "No matching products"
                            : "Select a product…"}
                        </option>
                        {candidateProducts.map((p) => (
                          <option key={p.id} value={p.id}>
                            {p.title} ({p.status})
                          </option>
                        ))}
                      </Select>
                    </Field>
                    <Button
                      variant="outline"
                      size="md"
                      disabled={!selectedProductId || saving}
                      onClick={() => {
                        const found = (productsQuery.data?.items ?? []).find(
                          (p) => p.id === selectedProductId,
                        );
                        if (!found?.id || memberIds.has(found.id)) return;
                        setProductsDraft([
                          ...memberProducts,
                          {
                            productId: found.id,
                            slug: found.slug,
                            title: found.title,
                            status: found.status,
                            position: memberProducts.length + 1,
                          },
                        ]);
                        setSelectedProductId("");
                      }}
                    >
                      <Plus className="h-4 w-4" aria-hidden="true" />
                      Add
                    </Button>
                  </div>
                ) : null}

                {memberProducts.length === 0 ? (
                  <EmptyState
                    title="No products assigned"
                    description="Add at least one non-archived product before publishing this collection."
                  />
                ) : (
                  <div className="divide-y divide-border rounded-[8px] border border-border">
                    {memberProducts.map((item, idx) => (
                      <div
                        key={item.productId}
                        className="flex flex-wrap items-center justify-between gap-2 px-3 py-2 text-sm"
                      >
                        <div className="min-w-0 flex flex-wrap items-center gap-2">
                          <span className="font-mono text-xs text-ink-muted">#{idx + 1}</span>
                          <span className="font-medium text-ink">{item.title}</span>
                          <ProductStatusBadge status={item.status} />
                          {item.status !== "PUBLISHED" ? (
                            <Badge tone="neutral">Hidden on storefront</Badge>
                          ) : null}
                        </div>
                        {!formDisabled ? (
                          <div className="flex items-center gap-1">
                            <Button
                              variant="ghost"
                              size="sm"
                              aria-label={`Move ${item.title} up`}
                              disabled={idx === 0 || saving}
                              onClick={() => {
                                const next = [...memberProducts];
                                const cur = next[idx]!;
                                next[idx] = next[idx - 1]!;
                                next[idx - 1] = cur;
                                setProductsDraft(next);
                              }}
                            >
                              <ArrowUp className="h-4 w-4" aria-hidden="true" />
                            </Button>
                            <Button
                              variant="ghost"
                              size="sm"
                              aria-label={`Move ${item.title} down`}
                              disabled={idx === memberProducts.length - 1 || saving}
                              onClick={() => {
                                const next = [...memberProducts];
                                const cur = next[idx]!;
                                next[idx] = next[idx + 1]!;
                                next[idx + 1] = cur;
                                setProductsDraft(next);
                              }}
                            >
                              <ArrowDown className="h-4 w-4" aria-hidden="true" />
                            </Button>
                            <Button
                              variant="ghost"
                              size="sm"
                              aria-label={`Remove ${item.title}`}
                              disabled={saving}
                              onClick={() =>
                                setProductsDraft(
                                  memberProducts.filter((p) => p.productId !== item.productId),
                                )
                              }
                            >
                              <Trash2 className="h-4 w-4 text-danger" aria-hidden="true" />
                            </Button>
                          </div>
                        ) : null}
                      </div>
                    ))}
                  </div>
                )}

                {!formDisabled ? (
                  <div className="flex flex-wrap justify-end gap-2">
                    <Button
                      variant="outline"
                      size="sm"
                      disabled={!productsDraft || saving}
                      onClick={() => setProductsDraft(null)}
                    >
                      Discard order
                    </Button>
                    <Button
                      variant="primary"
                      size="sm"
                      loading={saving}
                      disabled={!productsDraft}
                      onClick={() => void handleSaveProducts()}
                    >
                      Save products
                    </Button>
                  </div>
                ) : null}
              </div>
            ) : null}
          </div>
        )}
      </Dialog>

      <ConfirmDialog
        open={confirmAction === "publish"}
        onClose={() => setConfirmAction(null)}
        onConfirm={() => void handleLifecycle("publish")}
        title="Publish collection?"
        description="Publishing makes this collection visible on the storefront. Only PUBLISHED member products appear to shoppers; the slug becomes locked."
        confirmLabel="Publish collection"
        loading={saving}
      />

      <ConfirmDialog
        open={confirmAction === "archive"}
        onClose={() => setConfirmAction(null)}
        onConfirm={() => void handleLifecycle("archive")}
        title="Archive collection?"
        description="Archiving removes this collection from the storefront without deleting its assigned products."
        confirmLabel="Archive collection"
        destructive
        loading={saving}
      />

      <ConfirmDialog
        open={confirmAction === "discard"}
        onClose={() => setConfirmAction(null)}
        onConfirm={() => {
          setConfirmAction(null);
          onClose();
        }}
        title="Discard unsaved collection changes?"
        description="Closing will discard your unsaved metadata or product membership edits."
        confirmLabel="Discard and close"
        destructive
      />
    </>
  );
}
