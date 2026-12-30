import { useEffect, useMemo, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { ArrowDown, ArrowUp, Plus, RefreshCw, RotateCcw, Save, Send, Trash2 } from "lucide-react";
import type {
  MerchantThemeStateResponse,
  PublishedMediaAssetSummary,
  SaveThemeDraftRequest,
  StorefrontThemeHistoryResponse,
} from "@commerceos/api-client";
import {
  Alert,
  Badge,
  Button,
  Checkbox,
  ErrorState,
  Field,
  Input,
  Select,
  Skeleton,
} from "@commerceos/ui";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { ConfirmDialog } from "../../../components/feedback/ConfirmDialog";
import { PageHeader, SurfaceCard } from "../../../components/layout/PagePrimitives";
import { getMerchantErrorMessage, isMerchantApiError } from "../../../lib/api/errors";
import { merchantQueryKeys } from "../../../lib/query/query-keys";
import { formatIstTimestamp } from "../../staff/validation/staff-validation";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import {
  listMerchantThemeRevisions,
  publishMerchantThemeDraft,
  rollbackMerchantTheme,
} from "../api/publish-api";
import {
  getMerchantThemeState,
  listMerchantThemeMedia,
  saveMerchantThemeDraft,
} from "../api/theme-api";
import { ContrastFeedbackPanel } from "../components/ContrastFeedbackPanel";
import {
  RevisionHistoryPanel,
  type RevisionHistoryEntry,
} from "../components/RevisionHistoryPanel";
import { SignedPreviewAction } from "../components/SignedPreviewAction";
import { ThemeLocalPreview } from "../components/ThemeLocalPreview";
import { usePublishStepUp } from "../hooks/usePublishStepUp";
import {
  evaluateLocalThemeContrast,
  HEX_COLOR_RE,
  normalizeHexInput,
  serializeThemeForm,
  validateThemeFormClient,
  type ThemeFormState,
} from "../validation/theme-validation";

function stateToForm(data: MerchantThemeStateResponse): ThemeFormState {
  const source = data.draft ?? data.published;
  const settings = source?.settings;
  return {
    presetCode: source?.presetCode ?? "EDITORIAL_DEFAULT",
    brandName: settings?.brandName ?? "",
    accentColor: settings?.accentColor ?? "#171717",
    onAccentColor: settings?.onAccentColor ?? "#FFFFFF",
    fontPreset: settings?.fontPreset ?? "GEIST",
    layoutPreset: settings?.layoutPreset ?? "EDITORIAL",
    tagline: settings?.footer?.tagline ?? "",
    showPolicyLinks: settings?.footer?.showPolicyLinks ?? true,
    logoMediaId: settings?.logoMediaId ?? "",
    navigation: (settings?.navigation ?? []).map((item) => ({
      label: item.label ?? "",
      href: item.href ?? "/",
    })),
  };
}

export function ThemeEditorPage() {
  const { apiClient } = useMerchantRuntime();
  const { activeTenantId } = useMerchantWorkspace();
  const tenantId = activeTenantId ?? "";
  const [savedNotice, setSavedNotice] = useState<{
    readonly tenantId: string;
    readonly title: string;
    readonly message: string;
  } | null>(null);

  const themeQuery = useQuery({
    queryKey: merchantQueryKeys.tenant(tenantId).storefrontTheme(),
    queryFn: ({ signal }) => getMerchantThemeState(apiClient, signal),
    enabled: Boolean(tenantId),
    staleTime: 0,
    refetchOnMount: "always",
  });

  const mediaQuery = useQuery({
    queryKey: merchantQueryKeys.tenant(tenantId).storefrontThemeMedia(),
    queryFn: ({ signal }) => listMerchantThemeMedia(apiClient, signal),
    enabled: Boolean(tenantId),
  });

  const historyQuery = useQuery({
    queryKey: merchantQueryKeys.tenant(tenantId).storefrontThemeHistory(),
    queryFn: ({ signal }) => listMerchantThemeRevisions(apiClient, signal),
    enabled: Boolean(tenantId),
    staleTime: 0,
    refetchOnMount: "always",
  });

  const formKey = useMemo(() => {
    const data = themeQuery.data;
    if (!data) return `${tenantId}:loading`;
    const draftVer = data.draft?.version ?? 0;
    const pubVer = data.published?.version ?? 0;
    const updatedAt = data.draft?.updatedAt ?? data.published?.updatedAt ?? "";
    return `${tenantId}:${pubVer}:${draftVer}:${updatedAt}`;
  }, [tenantId, themeQuery.data]);

  const activeSavedNotice = savedNotice?.tenantId === tenantId ? savedNotice : null;

  return (
    <div className="space-y-6">
      <PageHeader
        title="Theme editor"
        description="Edit, preview, atomically publish, and roll back constrained storefront themes with deterministic WCAG 2.2 AA contrast validation."
        breadcrumbs={[{ label: "Overview", to: "/" }, { label: "Theme" }]}
        actions={
          <Button
            variant="outline"
            size="sm"
            onClick={() => {
              setSavedNotice(null);
              void themeQuery.refetch();
              void mediaQuery.refetch();
              void historyQuery.refetch();
            }}
            disabled={themeQuery.isFetching}
          >
            <RefreshCw className="h-3.5 w-3.5" aria-hidden="true" />
            Reload theme
          </Button>
        }
      />

      {themeQuery.isLoading ? (
        <SurfaceCard title="Loading theme configuration">
          <div className="space-y-3">
            <Skeleton className="h-6 w-48" />
            <Skeleton className="h-24 w-full" />
            <Skeleton className="h-24 w-full" />
          </div>
        </SurfaceCard>
      ) : themeQuery.isError || !themeQuery.data ? (
        <SurfaceCard title="Theme unavailable">
          <ErrorState
            title="Could not load storefront theme"
            description={getMerchantErrorMessage(themeQuery.error)}
            action={
              <Button variant="outline" size="sm" onClick={() => void themeQuery.refetch()}>
                Retry
              </Button>
            }
          />
        </SurfaceCard>
      ) : (
        <ThemeEditorForm
          key={formKey}
          tenantId={tenantId}
          initialData={themeQuery.data}
          mediaAssets={mediaQuery.data?.items ?? []}
          history={historyQuery.data}
          historyLoading={historyQuery.isLoading}
          historyError={historyQuery.isError ? getMerchantErrorMessage(historyQuery.error) : null}
          savedNotice={activeSavedNotice}
          onClearSavedMessage={() => setSavedNotice(null)}
          onSaved={(title, message) => setSavedNotice({ tenantId, title, message })}
          onReloadLatest={() => {
            setSavedNotice(null);
            void themeQuery.refetch();
            void historyQuery.refetch();
          }}
        />
      )}
    </div>
  );
}

function ThemeEditorForm({
  tenantId,
  initialData,
  mediaAssets,
  history,
  historyLoading,
  historyError,
  savedNotice,
  onClearSavedMessage,
  onSaved,
  onReloadLatest,
}: {
  readonly tenantId: string;
  readonly initialData: MerchantThemeStateResponse;
  readonly mediaAssets: readonly PublishedMediaAssetSummary[];
  readonly history: StorefrontThemeHistoryResponse | undefined;
  readonly historyLoading: boolean;
  readonly historyError: string | null;
  readonly savedNotice: { readonly title: string; readonly message: string } | null;
  readonly onClearSavedMessage: () => void;
  readonly onSaved: (title: string, message: string) => void;
  readonly onReloadLatest: () => void;
}) {
  const { apiClient } = useMerchantRuntime();
  const queryClient = useQueryClient();
  const runWithStepUp = usePublishStepUp();
  const { captureRequestScope, isScopeCurrent, beginPendingMutation } = useMerchantWorkspace();

  const initialForm = useMemo(() => stateToForm(initialData), [initialData]);
  const [form, setForm] = useState<ThemeFormState>(initialForm);
  const [saving, setSaving] = useState(false);
  const [publishing, setPublishing] = useState(false);
  const [publishOpen, setPublishOpen] = useState(false);
  const [rollbackTarget, setRollbackTarget] = useState<RevisionHistoryEntry | null>(null);
  const [discardOpen, setDiscardOpen] = useState(false);
  const [saveOutcome, setSaveOutcome] = useState<{
    readonly tone: "success" | "danger" | "warning";
    readonly title: string;
    readonly message: string;
    readonly isConflict?: boolean;
  } | null>(null);

  const isDirty = useMemo(
    () => serializeThemeForm(form) !== serializeThemeForm(initialForm),
    [form, initialForm],
  );
  const contrastEval = useMemo(
    () => evaluateLocalThemeContrast(form.accentColor, form.onAccentColor),
    [form.accentColor, form.onAccentColor],
  );
  const clientErrors = useMemo(() => validateThemeFormClient(form), [form]);

  useEffect(() => {
    if (!isDirty) return;
    const onBeforeUnload = (event: BeforeUnloadEvent) => {
      event.preventDefault();
      event.returnValue = "";
    };
    window.addEventListener("beforeunload", onBeforeUnload);
    return () => window.removeEventListener("beforeunload", onBeforeUnload);
  }, [isDirty]);

  const draftVersion = initialData.draft?.version ?? 0;
  const publishedVersion = initialData.published?.version ?? 0;
  const busy = saving || publishing;
  const historyEntries = useMemo<readonly RevisionHistoryEntry[]>(
    () =>
      (history?.items ?? []).map((item) => ({
        id: item.id ?? "",
        label: `Rev ${item.revision ?? 0} · ${item.presetCode ?? "THEME"}`,
        status: (item.status ?? "ARCHIVED") as "DRAFT" | "PUBLISHED" | "ARCHIVED",
        subtitle: item.settings?.brandName ?? "Theme snapshot",
        timestamp: item.publishedAt ?? item.updatedAt,
        basedOnPresent: Boolean(item.basedOnThemeId),
      })),
    [history],
  );

  async function refreshThemeAndHistory() {
    await queryClient.invalidateQueries({
      queryKey: merchantQueryKeys.tenant(tenantId).storefrontTheme(),
    });
    await queryClient.invalidateQueries({
      queryKey: merchantQueryKeys.tenant(tenantId).storefrontThemeHistory(),
    });
  }

  async function handleConfirmPublish() {
    if (busy || !initialData.draft) return;
    setPublishOpen(false);
    const scope = captureRequestScope();
    const release = beginPendingMutation(tenantId);
    setPublishing(true);
    setSaveOutcome(null);
    onClearSavedMessage();
    try {
      const outcome = await runWithStepUp(
        "Confirm your identity to publish this storefront theme draft live.",
        () => isScopeCurrent(scope),
        () => publishMerchantThemeDraft(apiClient, draftVersion),
      );
      if (!isScopeCurrent(scope)) return;
      if (!outcome.ok) {
        if (!outcome.cancelled && outcome.error) {
          const isConflict =
            isMerchantApiError(outcome.error) &&
            (outcome.error.kind === "PRECONDITION_FAILED" || outcome.error.kind === "CONFLICT");
          setSaveOutcome({
            tone: isConflict ? "warning" : "danger",
            title: isConflict ? "Theme changed before publish" : "Could not publish theme",
            message: getMerchantErrorMessage(outcome.error),
            isConflict,
          });
        }
        return;
      }
      const gateNote = outcome.value.storefrontPublished
        ? "Live storefront cache invalidation has been queued."
        : "Your workspace storefront remains unpublished until onboarding activation is completed.";
      onSaved(
        "Theme published",
        `Published theme revision ${outcome.value.revisionOrVersion}. ${gateNote}`,
      );
      await refreshThemeAndHistory();
    } finally {
      release();
      if (isScopeCurrent(scope)) setPublishing(false);
    }
  }

  async function handleConfirmRollback() {
    if (busy || !rollbackTarget) return;
    const target = rollbackTarget;
    setRollbackTarget(null);
    const scope = captureRequestScope();
    const release = beginPendingMutation(tenantId);
    setPublishing(true);
    setSaveOutcome(null);
    onClearSavedMessage();
    try {
      const outcome = await runWithStepUp(
        `Confirm your identity to restore ${target.label} as a new published revision.`,
        () => isScopeCurrent(scope),
        () => rollbackMerchantTheme(apiClient, publishedVersion, { targetThemeId: target.id }),
      );
      if (!isScopeCurrent(scope)) return;
      if (!outcome.ok) {
        if (!outcome.cancelled && outcome.error) {
          const isConflict =
            isMerchantApiError(outcome.error) &&
            (outcome.error.kind === "PRECONDITION_FAILED" || outcome.error.kind === "CONFLICT");
          setSaveOutcome({
            tone: isConflict ? "warning" : "danger",
            title: isConflict ? "Published theme changed" : "Could not restore theme revision",
            message: getMerchantErrorMessage(outcome.error),
            isConflict,
          });
        }
        return;
      }
      onSaved(
        "Theme revision restored",
        `Restored ${target.label} as new immutable revision ${outcome.value.revisionOrVersion}. Cache invalidation queued.`,
      );
      await refreshThemeAndHistory();
    } finally {
      release();
      if (isScopeCurrent(scope)) setPublishing(false);
    }
  }

  const presetOptions = initialData.allowedPresetCodes ?? [
    "EDITORIAL_DEFAULT",
    "MINIMAL_GRID",
    "WARM_CRAFT",
  ];
  const fontOptions = initialData.allowedFontPresets ?? ["GEIST", "INTER", "SYSTEM"];
  const layoutOptions = initialData.allowedLayoutPresets ?? [
    "EDITORIAL",
    "COMPACT_GRID",
    "SHOWCASE",
  ];

  async function handleSaveDraft() {
    if (saving) return;
    if (clientErrors.length > 0 || !contrastEval.valid) {
      setSaveOutcome({
        tone: "danger",
        title: "Fix validation issues before saving",
        message:
          clientErrors[0] ??
          "Resolve required WCAG 2.2 AA contrast failures highlighted below before saving.",
      });
      return;
    }

    const payload: SaveThemeDraftRequest = {
      presetCode: form.presetCode,
      settings: {
        brandName: form.brandName.trim(),
        accentColor: normalizeHexInput(form.accentColor),
        onAccentColor: normalizeHexInput(form.onAccentColor),
        fontPreset: form.fontPreset,
        layoutPreset: form.layoutPreset,
        navigation: form.navigation.map((item) => ({
          label: item.label.trim(),
          href: item.href.trim(),
        })),
        footer: {
          tagline: form.tagline.trim(),
          showPolicyLinks: form.showPolicyLinks,
        },
        ...(form.logoMediaId.trim() ? { logoMediaId: form.logoMediaId.trim() } : {}),
      },
    };

    const scope = captureRequestScope();
    const release = beginPendingMutation(tenantId);
    setSaving(true);
    setSaveOutcome(null);

    try {
      await saveMerchantThemeDraft(apiClient, draftVersion, payload);
      if (!isScopeCurrent(scope)) return;
      onSaved(
        "Theme draft saved",
        "Your changes are saved privately in the draft revision. The live storefront remains unchanged.",
      );
      await queryClient.invalidateQueries({
        queryKey: merchantQueryKeys.tenant(tenantId).storefrontTheme(),
      });
    } catch (err) {
      if (!isScopeCurrent(scope)) return;
      onClearSavedMessage();
      const isConflict = isMerchantApiError(err) && err.kind === "PRECONDITION_FAILED";
      setSaveOutcome({
        tone: isConflict ? "warning" : "danger",
        title: isConflict ? "Draft modified in another session" : "Could not save theme draft",
        message: isConflict
          ? "Another edit updated this theme draft first. Reload latest to avoid overwriting newer changes."
          : getMerchantErrorMessage(err),
        isConflict,
      });
    } finally {
      release();
      if (isScopeCurrent(scope)) setSaving(false);
    }
  }

  function updateNav(idx: number, patch: Partial<{ label: string; href: string }>) {
    setForm((prev) => ({
      ...prev,
      navigation: prev.navigation.map((item, i) => (i === idx ? { ...item, ...patch } : item)),
    }));
  }

  function moveNav(idx: number, delta: -1 | 1) {
    setForm((prev) => {
      const target = idx + delta;
      if (target < 0 || target >= prev.navigation.length) return prev;
      const next = [...prev.navigation];
      const temp = next[idx];
      if (!temp) return prev;
      next[idx] = next[target]!;
      next[target] = temp;
      return { ...prev, navigation: next };
    });
  }

  return (
    <div className="space-y-6">
      <SurfaceCard
        title="Revision status"
        description="Published snapshots are immutable. Edits save strictly to your private DRAFT revision."
        headerAction={
          <div className="flex flex-wrap gap-2">
            {isDirty ? (
              <Badge tone="warning">Unsaved changes</Badge>
            ) : (
              <Badge tone="success">In sync</Badge>
            )}
            <Badge tone={initialData.draft ? "info" : "neutral"}>
              {initialData.draft ? `Draft rev ${initialData.draft.revision}` : "No active draft"}
            </Badge>
          </div>
        }
      >
        <dl className="grid grid-cols-1 gap-3 text-xs sm:grid-cols-3">
          <div>
            <dt className="text-ink-muted">Published revision</dt>
            <dd className="font-semibold text-ink">
              Rev {initialData.published?.revision ?? 1} ·{" "}
              {initialData.published?.presetCode ?? "EDITORIAL_DEFAULT"}
            </dd>
          </div>
          <div>
            <dt className="text-ink-muted">Last published</dt>
            <dd className="text-ink">
              {initialData.published?.publishedAt
                ? formatIstTimestamp(initialData.published.publishedAt)
                : "—"}
            </dd>
          </div>
          <div>
            <dt className="text-ink-muted">Draft status</dt>
            <dd className="text-ink">
              {initialData.draft
                ? `Updated ${formatIstTimestamp(initialData.draft.updatedAt)} (v${initialData.draft.version})`
                : "Editing will create a new draft revision"}
            </dd>
          </div>
        </dl>
      </SurfaceCard>

      {saveOutcome ? (
        <Alert tone={saveOutcome.tone} title={saveOutcome.title}>
          <div className="space-y-2">
            <p>{saveOutcome.message}</p>
            {saveOutcome.isConflict ? (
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

      <div className="grid grid-cols-1 gap-6 xl:grid-cols-[minmax(0,1fr)_minmax(0,460px)]">
        <div className="space-y-6">
          <SurfaceCard title="Brand identity & layout">
            <div className="grid grid-cols-1 gap-4 sm:grid-cols-2">
              <Field id="theme-preset" label="Theme preset">
                <Select
                  id="theme-preset"
                  value={form.presetCode}
                  onChange={(e) => setForm((p) => ({ ...p, presetCode: e.target.value }))}
                >
                  {presetOptions.map((code) => (
                    <option key={code} value={code}>
                      {code}
                    </option>
                  ))}
                </Select>
              </Field>
              <Field id="theme-brand-name" label="Brand name" required>
                <Input
                  id="theme-brand-name"
                  value={form.brandName}
                  maxLength={120}
                  onChange={(e) => setForm((p) => ({ ...p, brandName: e.target.value }))}
                />
              </Field>
              <Field id="theme-font-preset" label="Font preset">
                <Select
                  id="theme-font-preset"
                  value={form.fontPreset}
                  onChange={(e) => setForm((p) => ({ ...p, fontPreset: e.target.value }))}
                >
                  {fontOptions.map((code) => (
                    <option key={code} value={code}>
                      {code}
                    </option>
                  ))}
                </Select>
              </Field>
              <Field id="theme-layout-preset" label="Layout preset">
                <Select
                  id="theme-layout-preset"
                  value={form.layoutPreset}
                  onChange={(e) => setForm((p) => ({ ...p, layoutPreset: e.target.value }))}
                >
                  {layoutOptions.map((code) => (
                    <option key={code} value={code}>
                      {code}
                    </option>
                  ))}
                </Select>
              </Field>
              <Field
                id="theme-logo-media"
                label="Published logo asset (optional)"
                description={
                  mediaAssets.length > 0
                    ? "Select an approved ClamAV-scanned image from this workspace."
                    : "No published workspace images available yet. Upload product images under /products first."
                }
              >
                <Select
                  id="theme-logo-media"
                  value={form.logoMediaId}
                  onChange={(e) => setForm((p) => ({ ...p, logoMediaId: e.target.value }))}
                >
                  <option value="">None (use brand monogram)</option>
                  {mediaAssets.map((asset) => (
                    <option key={asset.mediaId} value={asset.mediaId}>
                      {asset.altText} ({asset.width}×{asset.height})
                    </option>
                  ))}
                </Select>
              </Field>
            </div>
          </SurfaceCard>

          <SurfaceCard title="Colors & contrast safety">
            <div className="space-y-4">
              <div className="grid grid-cols-1 gap-4 sm:grid-cols-2">
                <ColorControl
                  id="theme-accent-color"
                  label="Accent color"
                  value={form.accentColor}
                  onChange={(val) => setForm((p) => ({ ...p, accentColor: val }))}
                />
                <ColorControl
                  id="theme-on-accent-color"
                  label="Button label on accent"
                  value={form.onAccentColor}
                  onChange={(val) => setForm((p) => ({ ...p, onAccentColor: val }))}
                />
              </div>
              <ContrastFeedbackPanel evaluation={contrastEval} />
            </div>
          </SurfaceCard>

          <SurfaceCard
            title="Header navigation"
            description="Up to 8 internal storefront links using safe relative routes starting with '/'."
            headerAction={
              <Button
                variant="outline"
                size="sm"
                disabled={form.navigation.length >= 8}
                onClick={() =>
                  setForm((p) => ({
                    ...p,
                    navigation: [...p.navigation, { label: "Collections", href: "/collections" }],
                  }))
                }
              >
                <Plus className="h-3.5 w-3.5" aria-hidden="true" />
                Add link
              </Button>
            }
          >
            <div className="space-y-3">
              {form.navigation.length === 0 ? (
                <p className="text-xs text-ink-muted">No custom header navigation items added.</p>
              ) : (
                form.navigation.map((item, idx) => (
                  <div
                    key={idx}
                    className="grid grid-cols-1 gap-2 rounded-[6px] border border-border bg-surface-subtle p-3 sm:grid-cols-[minmax(0,1fr)_minmax(0,1fr)_auto]"
                  >
                    <Field id={`theme-nav-label-${idx}`} label={`Link ${idx + 1} label`}>
                      <Input
                        id={`theme-nav-label-${idx}`}
                        value={item.label}
                        maxLength={40}
                        onChange={(e) => updateNav(idx, { label: e.target.value })}
                      />
                    </Field>
                    <Field id={`theme-nav-href-${idx}`} label={`Link ${idx + 1} path`}>
                      <Input
                        id={`theme-nav-href-${idx}`}
                        value={item.href}
                        maxLength={240}
                        onChange={(e) => updateNav(idx, { href: e.target.value })}
                      />
                    </Field>
                    <div className="flex items-end gap-1">
                      <Button
                        variant="outline"
                        size="sm"
                        aria-label={`Move link ${idx + 1} up`}
                        disabled={idx === 0}
                        onClick={() => moveNav(idx, -1)}
                      >
                        <ArrowUp className="h-3.5 w-3.5" aria-hidden="true" />
                      </Button>
                      <Button
                        variant="outline"
                        size="sm"
                        aria-label={`Move link ${idx + 1} down`}
                        disabled={idx === form.navigation.length - 1}
                        onClick={() => moveNav(idx, 1)}
                      >
                        <ArrowDown className="h-3.5 w-3.5" aria-hidden="true" />
                      </Button>
                      <Button
                        variant="outline"
                        size="sm"
                        aria-label={`Remove link ${idx + 1}`}
                        onClick={() =>
                          setForm((p) => ({
                            ...p,
                            navigation: p.navigation.filter((_, i) => i !== idx),
                          }))
                        }
                      >
                        <Trash2 className="h-3.5 w-3.5" aria-hidden="true" />
                      </Button>
                    </div>
                  </div>
                ))
              )}
            </div>
          </SurfaceCard>

          <SurfaceCard title="Footer">
            <div className="space-y-4">
              <Field id="theme-footer-tagline" label="Footer tagline">
                <Input
                  id="theme-footer-tagline"
                  value={form.tagline}
                  maxLength={160}
                  onChange={(e) => setForm((p) => ({ ...p, tagline: e.target.value }))}
                />
              </Field>
              <Checkbox
                id="theme-show-policy-links"
                label="Show policy & disclosure links in storefront footer"
                checked={form.showPolicyLinks}
                onChange={(e) => setForm((p) => ({ ...p, showPolicyLinks: e.target.checked }))}
              />
            </div>
          </SurfaceCard>

          {clientErrors.length > 0 ? (
            <Alert tone="danger" title="Schema validation issues">
              <ul className="list-disc space-y-1 pl-4 text-xs">
                {clientErrors.map((err) => (
                  <li key={err}>{err}</li>
                ))}
              </ul>
            </Alert>
          ) : null}

          <div className="flex flex-wrap items-center gap-3">
            <Button
              onClick={() => void handleSaveDraft()}
              disabled={busy || !isDirty || clientErrors.length > 0 || !contrastEval.valid}
            >
              <Save className="h-4 w-4" aria-hidden="true" />
              {saving ? "Saving draft…" : "Save draft"}
            </Button>
            <Button
              variant="outline"
              disabled={
                busy ||
                !initialData.draft ||
                isDirty ||
                clientErrors.length > 0 ||
                !contrastEval.valid
              }
              onClick={() => setPublishOpen(true)}
            >
              <Send className="h-4 w-4" aria-hidden="true" />
              {publishing ? "Publishing…" : "Publish draft"}
            </Button>
            <Button
              variant="outline"
              disabled={busy || !isDirty}
              onClick={() => setDiscardOpen(true)}
            >
              <RotateCcw className="h-4 w-4" aria-hidden="true" />
              Discard changes
            </Button>
          </div>
          {isDirty && initialData.draft ? (
            <p className="text-xs text-ink-muted">
              Save your local edits before publishing or rolling back.
            </p>
          ) : null}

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
        </div>

        <div className="space-y-4 xl:sticky xl:top-20 xl:self-start">
          <SurfaceCard
            title="Signed storefront preview"
            description="Open the real storefront rendering your last saved theme draft with private no-index headers."
          >
            <SignedPreviewAction target="THEME" isDirty={isDirty} />
          </SurfaceCard>
          <SurfaceCard title="Live token sample">
            <ThemeLocalPreview state={form} />
          </SurfaceCard>
        </div>
      </div>

      <ConfirmDialog
        open={publishOpen}
        title="Publish theme draft?"
        description="This atomically archives the previous published theme and promotes the saved draft revision as published. Workspaces that have not completed onboarding remain unpublished publicly."
        confirmLabel="Publish theme"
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
        title="Discard unsaved theme changes?"
        description="This reverts all local edits back to the last loaded draft or published theme values."
        confirmLabel="Discard changes"
        destructive
        onClose={() => setDiscardOpen(false)}
        onConfirm={() => {
          setForm(initialForm);
          setSaveOutcome(null);
          onClearSavedMessage();
          setDiscardOpen(false);
        }}
      />
    </div>
  );
}

function ColorControl({
  id,
  label,
  value,
  onChange,
}: {
  readonly id: string;
  readonly label: string;
  readonly value: string;
  readonly onChange: (value: string) => void;
}) {
  const safePickerVal = HEX_COLOR_RE.test(value.trim()) ? normalizeHexInput(value) : "#171717";
  return (
    <Field id={id} label={label} required>
      <div className="flex items-center gap-2">
        <input
          type="color"
          aria-label={`${label} color picker`}
          value={safePickerVal}
          onChange={(e) => onChange(e.target.value.toUpperCase())}
          className="h-10 w-12 shrink-0 cursor-pointer rounded-[4px] border border-border-strong bg-surface p-0.5"
        />
        <Input
          id={id}
          value={value}
          maxLength={7}
          className="font-mono uppercase"
          onChange={(e) => onChange(e.target.value)}
        />
      </div>
    </Field>
  );
}
