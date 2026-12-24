import { type FormEvent, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import type { CategoryResponse } from "@commerceos/api-client";
import {
  Alert,
  Badge,
  Button,
  Checkbox,
  Dialog,
  EmptyState,
  ErrorState,
  Field,
  Input,
  Select,
  Skeleton,
} from "@commerceos/ui";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { getMerchantErrorMessage, isMerchantApiError } from "../../../lib/api/errors";
import { merchantQueryKeys } from "../../../lib/query/query-keys";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import {
  createCatalogCategory,
  listCatalogCategories,
  updateCatalogCategory,
} from "../api/catalog-api";
import { isValidSlug, slugifyCatalogTitle } from "../validation/catalog-validation";

export interface CategoryManagerDialogProps {
  readonly open: boolean;
  readonly onClose: () => void;
  readonly tenantId: string;
  readonly readOnly: boolean;
}

export function CategoryManagerDialog({
  open,
  onClose,
  tenantId,
  readOnly,
}: CategoryManagerDialogProps) {
  const { apiClient } = useMerchantRuntime();
  const { captureRequestScope, isScopeCurrent, beginPendingMutation } = useMerchantWorkspace();
  const queryClient = useQueryClient();

  const [editing, setEditing] = useState<CategoryResponse | null>(null);
  const [title, setTitle] = useState("");
  const [slug, setSlug] = useState("");
  const [autoSlug, setAutoSlug] = useState(true);
  const [parentId, setParentId] = useState("");
  const [sortOrder, setSortOrder] = useState("0");
  const [active, setActive] = useState(true);
  const [saving, setSaving] = useState(false);
  const [errorMsg, setErrorMsg] = useState<string | null>(null);
  const [successMsg, setSuccessMsg] = useState<string | null>(null);

  const categoriesQuery = useQuery({
    queryKey: [...merchantQueryKeys.tenant(tenantId).all, "categories", "list"] as const,
    queryFn: ({ signal }) => listCatalogCategories(apiClient, { limit: 100 }, signal),
    enabled: open && Boolean(tenantId),
  });

  const categories = categoriesQuery.data?.items ?? [];

  function resetForm() {
    setEditing(null);
    setTitle("");
    setSlug("");
    setAutoSlug(true);
    setParentId("");
    setSortOrder("0");
    setActive(true);
    setErrorMsg(null);
  }

  function startEdit(cat: CategoryResponse) {
    setEditing(cat);
    setTitle(cat.title ?? "");
    setSlug(cat.slug ?? "");
    setAutoSlug(false);
    setParentId(cat.parentId ?? "");
    setSortOrder(String(cat.sortOrder ?? 0));
    setActive(Boolean(cat.active));
    setErrorMsg(null);
    setSuccessMsg(null);
  }

  async function handleSubmit(event: FormEvent) {
    event.preventDefault();
    if (readOnly || saving || !tenantId) return;

    if (!title.trim()) {
      setErrorMsg("Category title is required.");
      return;
    }
    if (!isValidSlug(slug)) {
      setErrorMsg("Slug must be 2–160 lowercase letters, digits, or single hyphens.");
      return;
    }
    const parsedSort = Number.parseInt(sortOrder, 10);
    if (!Number.isInteger(parsedSort) || parsedSort < 0) {
      setErrorMsg("Sort order must be a non-negative integer.");
      return;
    }

    const scope = captureRequestScope();
    const release = beginPendingMutation(tenantId);
    setSaving(true);
    setErrorMsg(null);
    setSuccessMsg(null);

    try {
      if (editing?.id && typeof editing.version === "number") {
        const hadParent = Boolean(editing.parentId);
        await updateCatalogCategory(apiClient, editing.id, editing.version, {
          title: title.trim(),
          slug: slug.trim().toLowerCase(),
          sortOrder: parsedSort,
          active,
          ...(parentId ? { parentId } : hadParent ? { clearParent: true } : {}),
        });
        if (!isScopeCurrent(scope)) return;
        setSuccessMsg(`Updated category "${title.trim()}".`);
      } else {
        await createCatalogCategory(apiClient, {
          title: title.trim(),
          slug: slug.trim().toLowerCase(),
          sortOrder: parsedSort,
          active,
          ...(parentId ? { parentId } : {}),
        });
        if (!isScopeCurrent(scope)) return;
        setSuccessMsg(`Created category "${title.trim()}".`);
      }
      resetForm();
      await queryClient.invalidateQueries({
        queryKey: [...merchantQueryKeys.tenant(tenantId).all, "categories"],
      });
      await queryClient.invalidateQueries({
        queryKey: merchantQueryKeys.tenant(tenantId).products(),
      });
    } catch (err) {
      if (!isScopeCurrent(scope)) return;
      if (isMerchantApiError(err) && err.kind === "PRECONDITION_FAILED") {
        setErrorMsg("This category changed elsewhere. Close and reopen or refresh before saving.");
      } else {
        setErrorMsg(getMerchantErrorMessage(err));
      }
    } finally {
      release();
      setSaving(false);
    }
  }

  return (
    <Dialog
      open={open}
      onClose={() => {
        if (!saving) {
          resetForm();
          setSuccessMsg(null);
          onClose();
        }
      }}
      title="Workspace categories"
      description="Manage hierarchical categories for this workspace (maximum depth 10). Parent deactivation hides descendants on the storefront."
      className="max-w-2xl"
      footer={
        <Button variant="outline" onClick={onClose} disabled={saving}>
          Close
        </Button>
      }
    >
      <div className="space-y-5">
        {successMsg ? (
          <Alert tone="success" title="Saved">
            {successMsg}
          </Alert>
        ) : null}
        {errorMsg ? (
          <Alert tone="danger" title="Category error">
            {errorMsg}
          </Alert>
        ) : null}

        {!readOnly ? (
          <form
            onSubmit={(e) => void handleSubmit(e)}
            className="space-y-3 rounded-[8px] border border-border bg-surface-subtle/50 p-4"
            noValidate
          >
            <div className="flex items-center justify-between gap-2">
              <h3 className="text-sm font-semibold text-ink">
                {editing ? `Edit "${editing.title}"` : "New category"}
              </h3>
              {editing ? (
                <Button type="button" variant="ghost" size="sm" onClick={resetForm}>
                  Cancel edit
                </Button>
              ) : null}
            </div>
            <div className="grid gap-3 sm:grid-cols-2">
              <Field label="Title" required>
                <Input
                  value={title}
                  maxLength={160}
                  disabled={saving}
                  onChange={(e) => {
                    const next = e.target.value;
                    setTitle(next);
                    if (autoSlug && !editing) {
                      setSlug(slugifyCatalogTitle(next));
                    }
                  }}
                  placeholder="e.g., Outerwear"
                />
              </Field>
              <Field label="Slug" required>
                <Input
                  value={slug}
                  maxLength={160}
                  disabled={saving}
                  onChange={(e) => {
                    setAutoSlug(false);
                    setSlug(e.target.value.toLowerCase());
                  }}
                  placeholder="e.g., outerwear"
                />
              </Field>
              <Field label="Parent category">
                <Select
                  value={parentId}
                  disabled={saving}
                  onChange={(e) => setParentId(e.target.value)}
                >
                  <option value="">None (top level)</option>
                  {categories
                    .filter((cat) => cat.id !== editing?.id)
                    .map((cat) => (
                      <option key={cat.id} value={cat.id}>
                        {cat.title} ({cat.slug})
                      </option>
                    ))}
                </Select>
              </Field>
              <Field label="Sort order">
                <Input
                  type="number"
                  min={0}
                  value={sortOrder}
                  disabled={saving}
                  onChange={(e) => setSortOrder(e.target.value)}
                />
              </Field>
            </div>
            <div className="flex flex-wrap items-center justify-between gap-2">
              <Checkbox
                checked={active}
                disabled={saving}
                onChange={(e) => setActive(e.target.checked)}
                label="Active"
              />
              <Button type="submit" variant="primary" size="sm" loading={saving}>
                {editing ? "Update category" : "Create category"}
              </Button>
            </div>
          </form>
        ) : null}

        {categoriesQuery.isLoading ? (
          <div className="space-y-2">
            <Skeleton className="h-10 w-full" />
            <Skeleton className="h-10 w-full" />
          </div>
        ) : categoriesQuery.isError ? (
          <ErrorState
            title="Unable to load categories"
            description={getMerchantErrorMessage(categoriesQuery.error)}
            action={
              <Button variant="outline" size="sm" onClick={() => void categoriesQuery.refetch()}>
                Retry
              </Button>
            }
          />
        ) : categories.length === 0 ? (
          <EmptyState
            title="No categories yet"
            description="Create a category above to organize products in this workspace."
          />
        ) : (
          <div className="divide-y divide-border rounded-[8px] border border-border">
            {categories.map((cat) => {
              const parent = categories.find((c) => c.id === cat.parentId);
              return (
                <div
                  key={cat.id}
                  className="flex flex-wrap items-center justify-between gap-3 px-4 py-3 text-sm"
                >
                  <div className="min-w-0 space-y-0.5">
                    <div className="flex flex-wrap items-center gap-2">
                      <span className="font-medium text-ink">{cat.title}</span>
                      <Badge tone={cat.effectiveActive ? "success" : "neutral"}>
                        {cat.effectiveActive
                          ? "Visible"
                          : cat.active
                            ? "Hidden by parent"
                            : "Inactive"}
                      </Badge>
                    </div>
                    <p className="font-mono text-xs text-ink-muted">
                      {cat.slug}
                      {parent ? ` · parent: ${parent.title}` : " · root"} · sort {cat.sortOrder} · v
                      {cat.version}
                    </p>
                  </div>
                  {!readOnly ? (
                    <Button variant="outline" size="sm" onClick={() => startEdit(cat)}>
                      Edit
                    </Button>
                  ) : null}
                </div>
              );
            })}
          </div>
        )}
      </div>
    </Dialog>
  );
}
