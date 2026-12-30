import { useEffect, useMemo, useRef, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { ArrowDown, ArrowUp, Plus, RefreshCw, RotateCcw, Save, Send, Trash2 } from "lucide-react";
import type {
  CreateDraftPageRequest,
  MerchantPageDetailResponse,
  MerchantPageSummaryView,
  SavePageDraftRequest,
  StorefrontPageHistoryResponse,
} from "@commerceos/api-client";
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
  Textarea,
  cn,
} from "@commerceos/ui";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { ConfirmDialog } from "../../../components/feedback/ConfirmDialog";
import { PageHeader, SurfaceCard } from "../../../components/layout/PagePrimitives";
import { getMerchantErrorMessage, isMerchantApiError } from "../../../lib/api/errors";
import { merchantQueryKeys } from "../../../lib/query/query-keys";
import { formatIstTimestamp } from "../../staff/validation/staff-validation";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import {
  createMerchantDraftPage,
  getMerchantStorefrontPage,
  listMerchantStorefrontPages,
  saveMerchantPageDraft,
} from "../api/pages-api";
import {
  listMerchantPageRevisions,
  publishMerchantPageDraft,
  rollbackMerchantPage,
} from "../api/publish-api";
import {
  RevisionHistoryPanel,
  type RevisionHistoryEntry,
} from "../components/RevisionHistoryPanel";
import { SignedPreviewAction } from "../components/SignedPreviewAction";
import { usePublishStepUp } from "../hooks/usePublishStepUp";
import {
  apiSectionToForm,
  defaultSectionItem,
  formSectionToApi,
  MAX_SECTIONS,
  SECTION_TYPE_LABELS,
  serializePageForm,
  type PageFormState,
  type PageSectionFormItem,
  type SupportedSectionType,
  validatePageFormClient,
} from "../validation/pages-validation";

function detailToForm(detail: MerchantPageDetailResponse): PageFormState {
  const source = detail.draft ?? detail.published;
  return {
    slug: detail.slug ?? "",
    title: source?.title ?? "",
    seoTitle: source?.seo?.title ?? "",
    seoDescription: source?.seo?.description ?? "",
    bodyText: source?.bodyText ?? "",
    sections: (source?.sections ?? []).map((sec, idx) => apiSectionToForm(sec, idx)),
  };
}

function emptyCreateForm(): PageFormState {
  return {
    slug: "",
    title: "",
    seoTitle: "",
    seoDescription: "",
    bodyText: "",
    sections: [defaultSectionItem("HERO", "create-hero-0")],
  };
}

export function PagesEditorPage() {
  const { apiClient } = useMerchantRuntime();
  const { activeTenantId } = useMerchantWorkspace();
  const tenantId = activeTenantId ?? "";

  const [selectedMode, setSelectedMode] = useState<
    { kind: "page"; slug: string } | { kind: "create" } | null
  >(null);
  const [savedNotice, setSavedNotice] = useState<{
    readonly tenantId: string;
    readonly slug: string;
    readonly title: string;
    readonly message: string;
  } | null>(null);

  const listQuery = useQuery({
    queryKey: merchantQueryKeys.tenant(tenantId).storefrontPages(),
    queryFn: ({ signal }) => listMerchantStorefrontPages(apiClient, signal),
    enabled: Boolean(tenantId),
    staleTime: 0,
    refetchOnMount: "always",
  });

  const pages = listQuery.data?.items ?? [];
  const activeSlug =
    selectedMode?.kind === "page"
      ? selectedMode.slug
      : selectedMode === null
        ? (pages[0]?.slug ?? null)
        : null;
  const isCreateMode = selectedMode?.kind === "create";

  const detailQuery = useQuery({
    queryKey: merchantQueryKeys.tenant(tenantId).storefrontPage(activeSlug ?? ""),
    queryFn: ({ signal }) => getMerchantStorefrontPage(apiClient, activeSlug!, signal),
    enabled: Boolean(tenantId) && Boolean(activeSlug) && !isCreateMode,
    staleTime: 0,
    refetchOnMount: "always",
  });

  const historyQuery = useQuery({
    queryKey: merchantQueryKeys.tenant(tenantId).storefrontPageHistory(activeSlug ?? ""),
    queryFn: ({ signal }) => listMerchantPageRevisions(apiClient, activeSlug!, signal),
    enabled: Boolean(tenantId) && Boolean(activeSlug) && !isCreateMode,
    staleTime: 0,
    refetchOnMount: "always",
  });

  const reservedSlugs = listQuery.data?.reservedSlugs ?? [];
  const allowedSectionTypes = (listQuery.data?.allowedSectionTypes ??
    Object.keys(SECTION_TYPE_LABELS)) as SupportedSectionType[];

  const formKey = useMemo(() => {
    if (isCreateMode) return `${tenantId}:create`;
    if (!detailQuery.data) return `${tenantId}:loading:${activeSlug ?? ""}`;
    const draftVer = detailQuery.data.draft?.version ?? 0;
    const pubVer = detailQuery.data.published?.version ?? 0;
    const updatedAt =
      detailQuery.data.draft?.updatedAt ?? detailQuery.data.published?.updatedAt ?? "";
    return `${tenantId}:${detailQuery.data.slug}:${pubVer}:${draftVer}:${updatedAt}`;
  }, [tenantId, isCreateMode, activeSlug, detailQuery.data]);

  const activeSavedNotice =
    savedNotice?.tenantId === tenantId && (isCreateMode ? false : savedNotice.slug === activeSlug)
      ? savedNotice
      : null;

  return (
    <div className="space-y-6">
      <PageHeader
        title="Storefront pages"
        description="Author, preview, atomically publish, and roll back storefront pages, SEO metadata, and validated content sections."
        breadcrumbs={[{ label: "Overview", to: "/" }, { label: "Pages" }]}
        actions={
          <div className="flex flex-wrap gap-2">
            <Button
              variant="outline"
              size="sm"
              onClick={() => {
                setSavedNotice(null);
                void listQuery.refetch();
                if (activeSlug) {
                  void detailQuery.refetch();
                  void historyQuery.refetch();
                }
              }}
              disabled={listQuery.isFetching || detailQuery.isFetching}
            >
              <RefreshCw className="h-3.5 w-3.5" aria-hidden="true" />
              Reload pages
            </Button>
            <Button
              size="sm"
              onClick={() => {
                setSavedNotice(null);
                setSelectedMode({ kind: "create" });
              }}
            >
              <Plus className="h-3.5 w-3.5" aria-hidden="true" />
              New draft page
            </Button>
          </div>
        }
      />

      {listQuery.isLoading ? (
        <SurfaceCard title="Loading pages">
          <div className="space-y-3">
            <Skeleton className="h-6 w-44" />
            <Skeleton className="h-24 w-full" />
          </div>
        </SurfaceCard>
      ) : listQuery.isError ? (
        <SurfaceCard title="Pages unavailable">
          <ErrorState
            title="Could not load storefront pages"
            description={getMerchantErrorMessage(listQuery.error)}
            action={
              <Button variant="outline" size="sm" onClick={() => void listQuery.refetch()}>
                Retry
              </Button>
            }
          />
        </SurfaceCard>
      ) : (
        <div className="grid grid-cols-1 gap-6 xl:grid-cols-[300px_minmax(0,1fr)]">
          <SurfaceCard title="Pages" description="Published snapshots and active drafts">
            {pages.length === 0 ? (
              <EmptyState
                title="No pages yet"
                description="Create a new draft page to get started."
              />
            ) : (
              <ul className="space-y-1.5" aria-label="Storefront pages list">
                {pages.map((item) => (
                  <PageListRow
                    key={item.slug}
                    item={item}
                    selected={!isCreateMode && item.slug === activeSlug}
                    onSelect={() => {
                      setSavedNotice(null);
                      setSelectedMode({ kind: "page", slug: item.slug ?? "" });
                    }}
                  />
                ))}
              </ul>
            )}
          </SurfaceCard>

          <div className="min-w-0">
            {isCreateMode ? (
              <PageEditorForm
                key={formKey}
                tenantId={tenantId}
                mode="create"
                detail={null}
                allowedSectionTypes={allowedSectionTypes}
                reservedSlugs={reservedSlugs}
                savedNotice={null}
                onClearSavedMessage={() => setSavedNotice(null)}
                onCreated={(slug) => {
                  setSavedNotice({
                    tenantId,
                    slug,
                    title: "Page draft created",
                    message:
                      "New draft page created privately. Review via signed preview and click Publish draft when ready.",
                  });
                  setSelectedMode({ kind: "page", slug });
                }}
                history={undefined}
                historyLoading={false}
                historyError={null}
                onSaved={() => {}}
                onReloadLatest={() => {}}
              />
            ) : !activeSlug ? (
              <SurfaceCard title="Select a page">
                <EmptyState
                  title="Choose a page to edit"
                  description="Select a page from the list or create a new draft page."
                />
              </SurfaceCard>
            ) : detailQuery.isLoading ? (
              <SurfaceCard title="Loading page draft">
                <div className="space-y-3">
                  <Skeleton className="h-6 w-56" />
                  <Skeleton className="h-32 w-full" />
                </div>
              </SurfaceCard>
            ) : detailQuery.isError || !detailQuery.data ? (
              <SurfaceCard title="Page unavailable">
                <ErrorState
                  title="Could not load page details"
                  description={getMerchantErrorMessage(detailQuery.error)}
                  action={
                    <Button variant="outline" size="sm" onClick={() => void detailQuery.refetch()}>
                      Retry
                    </Button>
                  }
                />
              </SurfaceCard>
            ) : (
              <PageEditorForm
                key={formKey}
                tenantId={tenantId}
                mode="edit"
                detail={detailQuery.data}
                allowedSectionTypes={allowedSectionTypes}
                reservedSlugs={reservedSlugs}
                history={historyQuery.data}
                historyLoading={historyQuery.isLoading}
                historyError={
                  historyQuery.isError ? getMerchantErrorMessage(historyQuery.error) : null
                }
                savedNotice={activeSavedNotice}
                onClearSavedMessage={() => setSavedNotice(null)}
                onCreated={() => {}}
                onSaved={(title, message) =>
                  setSavedNotice({
                    tenantId,
                    slug: detailQuery.data.slug ?? "",
                    title,
                    message,
                  })
                }
                onReloadLatest={() => {
                  setSavedNotice(null);
                  void detailQuery.refetch();
                  void historyQuery.refetch();
                }}
              />
            )}
          </div>
        </div>
      )}
    </div>
  );
}

function PageListRow({
  item,
  selected,
  onSelect,
}: {
  readonly item: MerchantPageSummaryView;
  readonly selected: boolean;
  readonly onSelect: () => void;
}) {
  return (
    <li>
      <button
        type="button"
        onClick={onSelect}
        aria-current={selected ? "page" : undefined}
        className={cn(
          "flex w-full flex-col gap-1 rounded-[6px] border px-3 py-2.5 text-left transition-colors focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus",
          selected
            ? "border-accent bg-surface-subtle text-ink"
            : "border-border bg-surface text-ink hover:bg-surface-subtle",
        )}
      >
        <div className="flex flex-wrap items-center justify-between gap-1.5">
          <span className="truncate text-sm font-medium">{item.title}</span>
          <div className="flex gap-1">
            {item.hasDraft ? <Badge tone="info">Draft</Badge> : null}
            {item.hasPublished ? <Badge tone="success">Published</Badge> : null}
          </div>
        </div>
        <span className="truncate font-mono text-[11px] text-ink-muted">/{item.slug}</span>
      </button>
    </li>
  );
}

function PageEditorForm({
  tenantId,
  mode,
  detail,
  allowedSectionTypes,
  reservedSlugs,
  history,
  historyLoading,
  historyError,
  savedNotice,
  onClearSavedMessage,
  onCreated,
  onSaved,
  onReloadLatest,
}: {
  readonly tenantId: string;
  readonly mode: "create" | "edit";
  readonly detail: MerchantPageDetailResponse | null;
  readonly allowedSectionTypes: readonly SupportedSectionType[];
  readonly reservedSlugs: readonly string[];
  readonly history: StorefrontPageHistoryResponse | undefined;
  readonly historyLoading: boolean;
  readonly historyError: string | null;
  readonly savedNotice: { readonly title: string; readonly message: string } | null;
  readonly onClearSavedMessage: () => void;
  readonly onCreated: (slug: string) => void;
  readonly onSaved: (title: string, message: string) => void;
  readonly onReloadLatest: () => void;
}) {
  const { apiClient } = useMerchantRuntime();
  const queryClient = useQueryClient();
  const runWithStepUp = usePublishStepUp();
  const { captureRequestScope, isScopeCurrent, beginPendingMutation } = useMerchantWorkspace();
  const seqRef = useRef(1);

  const initialForm = useMemo(
    () => (mode === "create" || !detail ? emptyCreateForm() : detailToForm(detail)),
    [mode, detail],
  );
  const [form, setForm] = useState<PageFormState>(initialForm);
  const [newSectionType, setNewSectionType] = useState<SupportedSectionType>("ANNOUNCEMENT");
  const [saving, setSaving] = useState(false);
  const [publishing, setPublishing] = useState(false);
  const [publishOpen, setPublishOpen] = useState(false);
  const [rollbackTarget, setRollbackTarget] = useState<RevisionHistoryEntry | null>(null);
  const [discardOpen, setDiscardOpen] = useState(false);
  const [outcome, setOutcome] = useState<{
    readonly tone: "danger" | "warning";
    readonly title: string;
    readonly message: string;
    readonly isConflict?: boolean;
  } | null>(null);

  const isCreate = mode === "create";
  const isDirty = useMemo(
    () => serializePageForm(form) !== serializePageForm(initialForm),
    [form, initialForm],
  );
  const clientErrors = useMemo(
    () => validatePageFormClient(form, isCreate, reservedSlugs),
    [form, isCreate, reservedSlugs],
  );
  const draftVersion = detail?.draft?.version ?? 0;
  const publishedVersion = detail?.published?.version ?? 0;
  const busy = saving || publishing;
  const historyEntries = useMemo<readonly RevisionHistoryEntry[]>(
    () =>
      (history?.items ?? []).map((item) => ({
        id: item.id ?? "",
        label: `v${item.version ?? 0} · ${item.title ?? detail?.slug ?? "Page"}`,
        status: (item.status ?? "ARCHIVED") as "DRAFT" | "PUBLISHED" | "ARCHIVED",
        subtitle: `/${item.slug ?? detail?.slug ?? ""}`,
        timestamp: item.publishedAt ?? item.updatedAt,
        basedOnPresent: Boolean(item.basedOnPageId),
      })),
    [history, detail?.slug],
  );

  async function refreshPageAndHistory(slug: string) {
    await queryClient.invalidateQueries({
      queryKey: merchantQueryKeys.tenant(tenantId).storefrontPages(),
    });
    await queryClient.invalidateQueries({
      queryKey: merchantQueryKeys.tenant(tenantId).storefrontPage(slug),
    });
    await queryClient.invalidateQueries({
      queryKey: merchantQueryKeys.tenant(tenantId).storefrontPageHistory(slug),
    });
  }

  async function handleConfirmPublish() {
    if (busy || isCreate || !detail?.draft || !detail.slug) return;
    const slug = detail.slug;
    setPublishOpen(false);
    const scope = captureRequestScope();
    const release = beginPendingMutation(tenantId);
    setPublishing(true);
    setOutcome(null);
    onClearSavedMessage();
    try {
      const result = await runWithStepUp(
        `Confirm your identity to publish /${slug} live.`,
        () => isScopeCurrent(scope),
        () => publishMerchantPageDraft(apiClient, slug, draftVersion),
      );
      if (!isScopeCurrent(scope)) return;
      if (!result.ok) {
        if (!result.cancelled && result.error) {
          const isConflict =
            isMerchantApiError(result.error) &&
            (result.error.kind === "PRECONDITION_FAILED" || result.error.kind === "CONFLICT");
          setOutcome({
            tone: isConflict ? "warning" : "danger",
            title: isConflict ? "Page changed before publish" : "Could not publish page",
            message: getMerchantErrorMessage(result.error),
            isConflict,
          });
        }
        return;
      }
      onSaved(
        "Page published",
        `Published /${slug} (v${result.value.revisionOrVersion}). Cache invalidation queued.`,
      );
      await refreshPageAndHistory(slug);
    } finally {
      release();
      if (isScopeCurrent(scope)) setPublishing(false);
    }
  }

  async function handleConfirmRollback() {
    if (busy || isCreate || !rollbackTarget || !detail?.slug) return;
    const slug = detail.slug;
    const target = rollbackTarget;
    setRollbackTarget(null);
    const scope = captureRequestScope();
    const release = beginPendingMutation(tenantId);
    setPublishing(true);
    setOutcome(null);
    onClearSavedMessage();
    try {
      const result = await runWithStepUp(
        `Confirm your identity to restore ${target.label} on /${slug}.`,
        () => isScopeCurrent(scope),
        () => rollbackMerchantPage(apiClient, slug, publishedVersion, { targetPageId: target.id }),
      );
      if (!isScopeCurrent(scope)) return;
      if (!result.ok) {
        if (!result.cancelled && result.error) {
          const isConflict =
            isMerchantApiError(result.error) &&
            (result.error.kind === "PRECONDITION_FAILED" || result.error.kind === "CONFLICT");
          setOutcome({
            tone: isConflict ? "warning" : "danger",
            title: isConflict ? "Published page changed" : "Could not restore page revision",
            message: getMerchantErrorMessage(result.error),
            isConflict,
          });
        }
        return;
      }
      onSaved(
        "Page revision restored",
        `Restored ${target.label} on /${slug} as new immutable v${result.value.revisionOrVersion}. Cache invalidation queued.`,
      );
      await refreshPageAndHistory(slug);
    } finally {
      release();
      if (isScopeCurrent(scope)) setPublishing(false);
    }
  }

  useEffect(() => {
    if (!isDirty) return;
    const onBeforeUnload = (event: BeforeUnloadEvent) => {
      event.preventDefault();
      event.returnValue = "";
    };
    window.addEventListener("beforeunload", onBeforeUnload);
    return () => window.removeEventListener("beforeunload", onBeforeUnload);
  }, [isDirty]);

  async function handleSave() {
    if (saving) return;
    if (clientErrors.length > 0) {
      setOutcome({
        tone: "danger",
        title: "Fix validation issues before saving",
        message: clientErrors[0] ?? "Resolve highlighted validation errors before saving.",
      });
      return;
    }

    const scope = captureRequestScope();
    const release = beginPendingMutation(tenantId);
    setSaving(true);
    setOutcome(null);
    onClearSavedMessage();

    const seo =
      form.seoTitle.trim() || form.seoDescription.trim()
        ? {
            title: form.seoTitle.trim() || undefined,
            description: form.seoDescription.trim() || undefined,
          }
        : undefined;
    const bodyText = form.bodyText.trim() ? form.bodyText : undefined;
    const sections = form.sections.map((s) => formSectionToApi(s));

    try {
      if (isCreate) {
        const slug = form.slug.trim().toLowerCase();
        const payload: CreateDraftPageRequest = {
          slug,
          title: form.title.trim(),
          seo,
          bodyText,
          sections,
        };
        const created = await createMerchantDraftPage(apiClient, payload);
        if (!isScopeCurrent(scope)) return;
        await queryClient.invalidateQueries({
          queryKey: merchantQueryKeys.tenant(tenantId).storefrontPages(),
        });
        onCreated(created.slug ?? slug);
      } else {
        const slug = detail?.slug ?? form.slug;
        const payload: SavePageDraftRequest = { title: form.title.trim(), seo, bodyText, sections };
        await saveMerchantPageDraft(apiClient, slug, draftVersion, payload);
        if (!isScopeCurrent(scope)) return;
        onSaved(
          "Page draft saved",
          "Your page changes are saved privately in the draft revision. The live storefront remains unchanged.",
        );
        await queryClient.invalidateQueries({
          queryKey: merchantQueryKeys.tenant(tenantId).storefrontPages(),
        });
        await queryClient.invalidateQueries({
          queryKey: merchantQueryKeys.tenant(tenantId).storefrontPage(slug),
        });
      }
    } catch (err) {
      if (!isScopeCurrent(scope)) return;
      const isConflict = isMerchantApiError(err) && err.kind === "PRECONDITION_FAILED";
      setOutcome({
        tone: isConflict ? "warning" : "danger",
        title: isConflict
          ? "Page draft modified in another session"
          : isCreate
            ? "Could not create draft page"
            : "Could not save page draft",
        message: isConflict
          ? "Another edit updated this page draft first. Reload latest to avoid overwriting newer changes."
          : getMerchantErrorMessage(err),
        isConflict,
      });
    } finally {
      release();
      if (isScopeCurrent(scope)) setSaving(false);
    }
  }

  function updateSection(idx: number, patch: Partial<PageSectionFormItem>) {
    setForm((prev) => ({
      ...prev,
      sections: prev.sections.map((sec, i) => (i === idx ? { ...sec, ...patch } : sec)),
    }));
  }

  function moveSection(idx: number, delta: -1 | 1) {
    setForm((prev) => {
      const target = idx + delta;
      if (target < 0 || target >= prev.sections.length) return prev;
      const next = [...prev.sections];
      const current = next[idx];
      if (!current) return prev;
      next[idx] = next[target]!;
      next[target] = current;
      return { ...prev, sections: next };
    });
  }

  return (
    <div className="space-y-6">
      <SurfaceCard
        title={isCreate ? "Create new draft page" : `Editing /${detail?.slug}`}
        description={
          isCreate
            ? "Draft pages stay private and are excluded from public storefront routes, sitemaps, and search indexing."
            : "Published snapshots are immutable. Changes save strictly to your private DRAFT revision."
        }
        headerAction={
          <div className="flex flex-wrap gap-2">
            {isDirty ? (
              <Badge tone="warning">Unsaved changes</Badge>
            ) : (
              <Badge tone="success">In sync</Badge>
            )}
            {!isCreate && detail?.draft ? (
              <Badge tone="info">Draft v{detail.draft.version}</Badge>
            ) : !isCreate ? (
              <Badge tone="neutral">No active draft</Badge>
            ) : null}
          </div>
        }
      >
        {!isCreate && detail ? (
          <div className="space-y-4">
            <dl className="grid grid-cols-1 gap-3 text-xs sm:grid-cols-3">
              <div>
                <dt className="text-ink-muted">Slug status</dt>
                <dd className="font-semibold text-ink">
                  {detail.slugLocked ? "Locked (published route)" : "Draft-only slug"}
                </dd>
              </div>
              <div>
                <dt className="text-ink-muted">Published snapshot</dt>
                <dd className="text-ink">
                  {detail.published?.publishedAt
                    ? formatIstTimestamp(detail.published.publishedAt)
                    : "Not published"}
                </dd>
              </div>
              <div>
                <dt className="text-ink-muted">Last draft update</dt>
                <dd className="text-ink">
                  {detail.draft ? formatIstTimestamp(detail.draft.updatedAt) : "—"}
                </dd>
              </div>
            </dl>
            <div className="border-t border-border pt-3">
              <SignedPreviewAction target="PAGE" pageSlug={detail.slug} isDirty={isDirty} />
            </div>
          </div>
        ) : (
          <p className="text-xs text-ink-muted">
            Policy and legal pages should be authored and verified by your legal counsel before
            publishing. CommerceOS never fabricates statutory terms.
          </p>
        )}
      </SurfaceCard>

      {outcome ? (
        <Alert tone={outcome.tone} title={outcome.title}>
          <div className="space-y-2">
            <p>{outcome.message}</p>
            {outcome.isConflict ? (
              <Button variant="outline" size="sm" onClick={onReloadLatest}>
                Reload latest draft
              </Button>
            ) : null}
          </div>
        </Alert>
      ) : savedNotice ? (
        <Alert tone="success" title={savedNotice.title}>
          <p>{savedNotice.message}</p>
        </Alert>
      ) : null}

      <SurfaceCard title="Page metadata & body">
        <div className="space-y-4">
          <div className="grid grid-cols-1 gap-4 sm:grid-cols-2">
            <Field
              id="page-slug"
              label="Page slug"
              required
              description={
                isCreate
                  ? "Lowercase kebab-case (reserved routes like home, cart, checkout are blocked)."
                  : "Slug is locked for existing pages to prevent broken storefront links."
              }
            >
              <Input
                id="page-slug"
                value={form.slug}
                disabled={!isCreate}
                maxLength={160}
                className="font-mono"
                onChange={(e) => setForm((p) => ({ ...p, slug: e.target.value }))}
              />
            </Field>
            <Field id="page-title" label="Page title" required>
              <Input
                id="page-title"
                value={form.title}
                maxLength={160}
                onChange={(e) => setForm((p) => ({ ...p, title: e.target.value }))}
              />
            </Field>
            <Field id="page-seo-title" label="SEO title">
              <Input
                id="page-seo-title"
                value={form.seoTitle}
                maxLength={120}
                onChange={(e) => setForm((p) => ({ ...p, seoTitle: e.target.value }))}
              />
            </Field>
            <Field id="page-seo-description" label="SEO description">
              <Input
                id="page-seo-description"
                value={form.seoDescription}
                maxLength={320}
                onChange={(e) => setForm((p) => ({ ...p, seoDescription: e.target.value }))}
              />
            </Field>
          </div>
          <Field
            id="page-body-text"
            label="Page body text"
            description="Safe plain text only. Raw HTML tags, scripts, inline events, CSS expressions, and unsafe URI schemes are rejected."
          >
            <Textarea
              id="page-body-text"
              rows={6}
              maxLength={10_000}
              value={form.bodyText}
              onChange={(e) => setForm((p) => ({ ...p, bodyText: e.target.value }))}
            />
          </Field>
        </div>
      </SurfaceCard>

      <SurfaceCard
        title="Structured content sections"
        description={`Up to ${MAX_SECTIONS} validated block sections. Reorder with keyboard-accessible Move Up / Move Down buttons.`}
        headerAction={
          <div className="flex flex-wrap items-center gap-2">
            <label htmlFor="add-section-type" className="sr-only">
              Section type to add
            </label>
            <Select
              id="add-section-type"
              value={newSectionType}
              className="w-auto min-w-[190px]"
              onChange={(e) => setNewSectionType(e.target.value as SupportedSectionType)}
            >
              {allowedSectionTypes.map((type) => (
                <option key={type} value={type}>
                  {SECTION_TYPE_LABELS[type] ?? type}
                </option>
              ))}
            </Select>
            <Button
              variant="outline"
              size="sm"
              disabled={form.sections.length >= MAX_SECTIONS}
              onClick={() => {
                const key = `added-${seqRef.current++}`;
                setForm((p) => ({
                  ...p,
                  sections: [...p.sections, defaultSectionItem(newSectionType, key)],
                }));
              }}
            >
              <Plus className="h-3.5 w-3.5" aria-hidden="true" />
              Add section
            </Button>
          </div>
        }
      >
        <div className="space-y-4">
          {form.sections.length === 0 ? (
            <p className="text-xs text-ink-muted">No structured sections added to this page.</p>
          ) : (
            form.sections.map((sec, idx) => (
              <SectionCard
                key={sec.localKey}
                section={sec}
                idx={idx}
                total={form.sections.length}
                onChange={(patch) => updateSection(idx, patch)}
                onMove={(delta) => moveSection(idx, delta)}
                onRemove={() =>
                  setForm((p) => ({
                    ...p,
                    sections: p.sections.filter((_, i) => i !== idx),
                  }))
                }
              />
            ))
          )}
        </div>
      </SurfaceCard>

      {clientErrors.length > 0 ? (
        <Alert tone="danger" title="Validation issues">
          <ul className="list-disc space-y-1 pl-4 text-xs">
            {clientErrors.map((err) => (
              <li key={err}>{err}</li>
            ))}
          </ul>
        </Alert>
      ) : null}

      <div className="flex flex-wrap items-center gap-3">
        <Button
          onClick={() => void handleSave()}
          disabled={busy || (!isCreate && !isDirty) || clientErrors.length > 0}
        >
          <Save className="h-4 w-4" aria-hidden="true" />
          {saving ? "Saving…" : isCreate ? "Create draft page" : "Save draft"}
        </Button>
        {!isCreate ? (
          <Button
            variant="outline"
            disabled={busy || !detail?.draft || isDirty || clientErrors.length > 0}
            onClick={() => setPublishOpen(true)}
          >
            <Send className="h-4 w-4" aria-hidden="true" />
            {publishing ? "Publishing…" : "Publish draft"}
          </Button>
        ) : null}
        <Button variant="outline" disabled={busy || !isDirty} onClick={() => setDiscardOpen(true)}>
          <RotateCcw className="h-4 w-4" aria-hidden="true" />
          Discard changes
        </Button>
      </div>
      {!isCreate && isDirty && detail?.draft ? (
        <p className="text-xs text-ink-muted">
          Save your local edits before publishing or rolling back.
        </p>
      ) : null}

      {!isCreate && detail ? (
        <SurfaceCard
          title="Revision history & rollback"
          description="Historical snapshots remain immutable. Restoring creates a new published copy."
        >
          <RevisionHistoryPanel
            entries={historyEntries}
            loading={historyLoading}
            errorMessage={historyError}
            disabled={busy || isDirty}
            onRestore={(entry) => setRollbackTarget(entry)}
          />
        </SurfaceCard>
      ) : null}

      <ConfirmDialog
        open={publishOpen}
        title={`Publish /${detail?.slug ?? "page"}?`}
        description="This atomically archives the previous published snapshot and promotes the saved draft revision as published. Workspaces that have not completed onboarding remain unpublished publicly."
        confirmLabel="Publish page"
        onClose={() => setPublishOpen(false)}
        onConfirm={() => void handleConfirmPublish()}
      />

      <ConfirmDialog
        open={Boolean(rollbackTarget)}
        title={`Restore ${rollbackTarget?.label ?? "revision"}?`}
        description="This re-validates the archived snapshot and creates a new immutable PUBLISHED copy. Existing history rows are preserved."
        confirmLabel="Restore revision"
        onClose={() => setRollbackTarget(null)}
        onConfirm={() => void handleConfirmRollback()}
      />

      <ConfirmDialog
        open={discardOpen}
        title="Discard unsaved page changes?"
        description="This reverts all local edits back to the last loaded draft or published values."
        confirmLabel="Discard changes"
        destructive
        onClose={() => setDiscardOpen(false)}
        onConfirm={() => {
          setForm(initialForm);
          setOutcome(null);
          onClearSavedMessage();
          setDiscardOpen(false);
        }}
      />
    </div>
  );
}

function SectionCard({
  section,
  idx,
  total,
  onChange,
  onMove,
  onRemove,
}: {
  readonly section: PageSectionFormItem;
  readonly idx: number;
  readonly total: number;
  readonly onChange: (patch: Partial<PageSectionFormItem>) => void;
  readonly onMove: (delta: -1 | 1) => void;
  readonly onRemove: () => void;
}) {
  const prefix = `sec-${idx}`;
  return (
    <div className="space-y-3 rounded-[6px] border border-border bg-surface-subtle p-4">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <div className="flex items-center gap-2">
          <Badge tone="neutral">#{idx + 1}</Badge>
          <span className="text-xs font-semibold text-ink">
            {SECTION_TYPE_LABELS[section.type] ?? section.type}
          </span>
        </div>
        <div className="flex gap-1">
          <Button
            variant="outline"
            size="sm"
            aria-label={`Move section ${idx + 1} up`}
            disabled={idx === 0}
            onClick={() => onMove(-1)}
          >
            <ArrowUp className="h-3.5 w-3.5" aria-hidden="true" />
          </Button>
          <Button
            variant="outline"
            size="sm"
            aria-label={`Move section ${idx + 1} down`}
            disabled={idx === total - 1}
            onClick={() => onMove(1)}
          >
            <ArrowDown className="h-3.5 w-3.5" aria-hidden="true" />
          </Button>
          <Button
            variant="outline"
            size="sm"
            aria-label={`Remove section ${idx + 1}`}
            onClick={onRemove}
          >
            <Trash2 className="h-3.5 w-3.5" aria-hidden="true" />
          </Button>
        </div>
      </div>

      {section.type === "ANNOUNCEMENT" ? (
        <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
          <Field id={`${prefix}-text`} label="Announcement text" required>
            <Input
              id={`${prefix}-text`}
              value={section.text ?? ""}
              maxLength={200}
              onChange={(e) => onChange({ text: e.target.value })}
            />
          </Field>
          <Field id={`${prefix}-href`} label="Link path (optional)">
            <Input
              id={`${prefix}-href`}
              value={section.href ?? ""}
              maxLength={240}
              onChange={(e) => onChange({ href: e.target.value })}
            />
          </Field>
        </div>
      ) : section.type === "HERO" ? (
        <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
          <Field id={`${prefix}-heading`} label="Heading" required>
            <Input
              id={`${prefix}-heading`}
              value={section.heading ?? ""}
              maxLength={140}
              onChange={(e) => onChange({ heading: e.target.value })}
            />
          </Field>
          <Field id={`${prefix}-subheading`} label="Subheading">
            <Input
              id={`${prefix}-subheading`}
              value={section.subheading ?? ""}
              maxLength={320}
              onChange={(e) => onChange({ subheading: e.target.value })}
            />
          </Field>
          <Field id={`${prefix}-cta-label`} label="CTA label">
            <Input
              id={`${prefix}-cta-label`}
              value={section.ctaLabel ?? ""}
              maxLength={48}
              onChange={(e) => onChange({ ctaLabel: e.target.value })}
            />
          </Field>
          <Field id={`${prefix}-cta-href`} label="CTA path">
            <Input
              id={`${prefix}-cta-href`}
              value={section.ctaHref ?? ""}
              maxLength={240}
              onChange={(e) => onChange({ ctaHref: e.target.value })}
            />
          </Field>
        </div>
      ) : section.type === "FEATURED_COLLECTIONS" || section.type === "NEW_ARRIVALS" ? (
        <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
          <Field id={`${prefix}-heading`} label="Heading" required>
            <Input
              id={`${prefix}-heading`}
              value={section.heading ?? ""}
              maxLength={100}
              onChange={(e) => onChange({ heading: e.target.value })}
            />
          </Field>
          <Field id={`${prefix}-max-items`} label="Max items (1–12)" required>
            <Input
              id={`${prefix}-max-items`}
              type="number"
              min={1}
              max={12}
              value={String(section.maxItems ?? 4)}
              onChange={(e) => onChange({ maxItems: Number.parseInt(e.target.value, 10) || 1 })}
            />
          </Field>
        </div>
      ) : section.type === "TRUST_POLICY_STRIP" ? (
        <Field
          id={`${prefix}-items`}
          label="Trust / policy statements (one per line, 1–6)"
          required
        >
          <Textarea
            id={`${prefix}-items`}
            rows={3}
            value={section.itemsText ?? ""}
            onChange={(e) => onChange({ itemsText: e.target.value })}
          />
        </Field>
      ) : (
        <Field id={`${prefix}-copyright`} label="Copyright text" required>
          <Input
            id={`${prefix}-copyright`}
            value={section.copyright ?? ""}
            maxLength={160}
            onChange={(e) => onChange({ copyright: e.target.value })}
          />
        </Field>
      )}
    </div>
  );
}
