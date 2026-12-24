import { type FormEvent, useMemo, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Plus, Trash2 } from "lucide-react";
import type { SizeGuideResponse } from "@commerceos/api-client";
import {
  Alert,
  Badge,
  Button,
  Checkbox,
  Dialog,
  ErrorState,
  Field,
  Input,
  Select,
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
import { createSizeGuide, listSizeGuides, updateSizeGuide } from "../api/size-guides-api";
import { formatCatalogTimestamp } from "../catalog-format";
import {
  convertSizeGuideMeasurement,
  type EditableColumn,
  type EditableRow,
  formatSizeGuideValue,
  isValidSizeGuideCode,
  MAX_SIZE_GUIDE_COLUMNS,
  MAX_SIZE_GUIDE_ROWS,
  type SizeGuideUnit,
  toColumnKey,
  validateSizeGuideTable,
} from "../validation/size-guide-validation";

export function SizeGuidesPage() {
  const { apiClient } = useMerchantRuntime();
  const { status: workspaceStatus, activeTenantId, activeWorkspace } = useMerchantWorkspace();
  const tenantId = activeTenantId ?? "";
  const evaluator = createPermissionEvaluator(activeWorkspace, workspaceStatus === "ready");
  const canWrite = evaluator.hasPermission("CATALOG_WRITE");

  const [activeFilter, setActiveFilter] = useState<"" | "true" | "false">("");
  const [loadedSearch, setLoadedSearch] = useState("");
  const [pageSize, setPageSize] = useState(20);
  const [cursorStack, setCursorStack] = useState<readonly (string | undefined)[]>([undefined]);
  const [editorTarget, setEditorTarget] = useState<
    | { readonly mode: "create" }
    | { readonly mode: "edit"; readonly guide: SizeGuideResponse }
    | null
  >(null);

  const currentCursor = cursorStack[cursorStack.length - 1];
  const guidesQuery = useQuery({
    queryKey: [
      ...merchantQueryKeys.tenant(tenantId).all,
      "sizeGuides",
      "list",
      activeFilter || "ALL",
      pageSize,
      currentCursor ?? "FIRST",
    ] as const,
    queryFn: ({ signal }) =>
      listSizeGuides(
        apiClient,
        {
          ...(activeFilter === "true"
            ? { active: true }
            : activeFilter === "false"
              ? { active: false }
              : {}),
          ...(currentCursor ? { cursor: currentCursor } : {}),
          limit: pageSize,
        },
        signal,
      ),
    enabled: Boolean(tenantId),
  });

  const filteredItems = useMemo(() => {
    const raw = guidesQuery.data?.items ?? [];
    const q = loadedSearch.trim().toLowerCase();
    if (!q) return raw;
    return raw.filter(
      (g) => (g.title ?? "").toLowerCase().includes(q) || (g.code ?? "").toLowerCase().includes(q),
    );
  }, [guidesQuery.data?.items, loadedSearch]);

  return (
    <div className="space-y-6">
      <PageHeader
        title="Size guides"
        description="Domain-neutral reusable measurement templates shared across products. Preview toggling between cm and in never overwrites canonical stored values."
        breadcrumbs={[{ label: "Overview", to: "/" }, { label: "Size guides" }]}
        actions={
          canWrite ? (
            <Button variant="primary" size="md" onClick={() => setEditorTarget({ mode: "create" })}>
              <Plus className="h-4 w-4" aria-hidden="true" />
              New size guide
            </Button>
          ) : null
        }
      />

      {guidesQuery.isError ? (
        <ErrorState
          title="Unable to load size guides"
          description={getMerchantErrorMessage(guidesQuery.error)}
          action={
            <Button variant="outline" size="sm" onClick={() => void guidesQuery.refetch()}>
              Retry
            </Button>
          }
        />
      ) : (
        <DataTableContainer
          caption="Reusable size-guide templates"
          toolbar={
            <DataTableToolbar
              searchValue={loadedSearch}
              onSearchChange={setLoadedSearch}
              searchLabel="Filter size guides on loaded page"
              searchPlaceholder="Filter title or code on this page…"
              filterSlot={
                <div className="flex flex-wrap items-center gap-2">
                  <label htmlFor="size-guides-active-filter" className="sr-only">
                    Filter by status
                  </label>
                  <Select
                    id="size-guides-active-filter"
                    className="min-h-10 w-auto min-w-[130px]"
                    value={activeFilter}
                    onChange={(e) => {
                      setActiveFilter(e.target.value as "" | "true" | "false");
                      setCursorStack([undefined]);
                    }}
                  >
                    <option value="">All statuses</option>
                    <option value="true">Active</option>
                    <option value="false">Inactive</option>
                  </Select>
                  <label htmlFor="size-guides-page-size" className="sr-only">
                    Page size
                  </label>
                  <Select
                    id="size-guides-page-size"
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
            hasPrevious: cursorStack.length > 1 && !guidesQuery.isFetching,
            hasNext:
              Boolean(guidesQuery.data?.hasMore && guidesQuery.data?.nextCursor) &&
              !guidesQuery.isFetching,
            onPrevious: () => setCursorStack((prev) => prev.slice(0, -1)),
            onNext: () => {
              const next = guidesQuery.data?.nextCursor;
              if (next) setCursorStack((prev) => [...prev, next]);
            },
            pageLabel: `Page ${cursorStack.length}`,
          }}
        >
          <thead className="border-b border-border bg-surface-subtle">
            <tr>
              <DataTableHeaderCell>Size guide</DataTableHeaderCell>
              <DataTableHeaderCell>Unit</DataTableHeaderCell>
              <DataTableHeaderCell>Dimensions</DataTableHeaderCell>
              <DataTableHeaderCell>Status</DataTableHeaderCell>
              <DataTableHeaderCell>Updated</DataTableHeaderCell>
              <DataTableHeaderCell align="right">Actions</DataTableHeaderCell>
            </tr>
          </thead>
          {guidesQuery.isLoading ? (
            <DataTableLoadingRows columns={6} rows={4} />
          ) : filteredItems.length === 0 ? (
            <DataTableEmptyRow
              colSpan={6}
              title="No size guides found"
              description="Create a reusable measurement template to attach to products."
            />
          ) : (
            <tbody className="divide-y divide-border bg-surface">
              {filteredItems.map((row) => (
                <tr
                  key={row.id ?? row.code}
                  className="transition-colors hover:bg-surface-subtle/50"
                >
                  <td className="px-4 py-3">
                    <div className="min-w-0">
                      <p className="truncate font-medium text-ink">{row.title}</p>
                      <p className="truncate font-mono text-xs text-ink-muted">{row.code}</p>
                    </div>
                  </td>
                  <td className="px-4 py-3">
                    <Badge tone="neutral">{row.unitDefault ?? "CM"}</Badge>
                  </td>
                  <td className="px-4 py-3">
                    <span className="cos-tabular text-xs text-ink-muted">
                      {row.measurements?.rows?.length ?? 0} rows ×{" "}
                      {row.measurements?.columns?.length ?? 0} cols
                    </span>
                  </td>
                  <td className="px-4 py-3">
                    <Badge tone={row.active ? "success" : "warning"}>
                      {row.active ? "Active" : "Inactive"}
                    </Badge>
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
                      onClick={() => setEditorTarget({ mode: "edit", guide: row })}
                    >
                      {canWrite ? "Edit" : "View"}
                    </Button>
                  </td>
                </tr>
              ))}
            </tbody>
          )}
        </DataTableContainer>
      )}

      {editorTarget ? (
        <SizeGuideEditorDialog
          key={
            editorTarget.mode === "create"
              ? "create"
              : `${tenantId}:${editorTarget.guide.id}:${editorTarget.guide.version}`
          }
          mode={editorTarget.mode}
          guide={editorTarget.mode === "edit" ? editorTarget.guide : undefined}
          tenantId={tenantId}
          readOnly={!canWrite}
          onClose={() => setEditorTarget(null)}
        />
      ) : null}
    </div>
  );
}

interface SizeGuideEditorDialogProps {
  readonly mode: "create" | "edit";
  readonly guide?: SizeGuideResponse;
  readonly tenantId: string;
  readonly readOnly: boolean;
  readonly onClose: () => void;
}

function makeInitialColumns(guide?: SizeGuideResponse): EditableColumn[] {
  if (guide?.measurements?.columns && guide.measurements.columns.length > 0) {
    return guide.measurements.columns.map((c, idx) => ({
      id: `col-${idx}-${c.key}`,
      key: c.key ?? `col_${idx + 1}`,
      label: c.label ?? "",
    }));
  }
  return [
    { id: "col-0", key: "width", label: "Width" },
    { id: "col-1", key: "length", label: "Length" },
  ];
}

function makeInitialRows(guide?: SizeGuideResponse): EditableRow[] {
  if (guide?.measurements?.rows && guide.measurements.rows.length > 0) {
    return guide.measurements.rows.map((r, idx) => {
      const vals: Record<string, string> = {};
      for (const [k, v] of Object.entries(r.values ?? {})) {
        vals[k] = String(v);
      }
      return { id: `row-${idx}-${r.label}`, label: r.label ?? "", values: vals };
    });
  }
  return [{ id: "row-0", label: "Standard", values: { width: "", length: "" } }];
}

function SizeGuideEditorDialog({
  mode,
  guide,
  tenantId,
  readOnly,
  onClose,
}: SizeGuideEditorDialogProps) {
  const { apiClient } = useMerchantRuntime();
  const { captureRequestScope, isScopeCurrent, beginPendingMutation } = useMerchantWorkspace();
  const queryClient = useQueryClient();

  const [code, setCode] = useState(guide?.code ?? "");
  const [title, setTitle] = useState(guide?.title ?? "");
  const [unitDefault, setUnitDefault] = useState<SizeGuideUnit>(guide?.unitDefault ?? "CM");
  const [previewUnit, setPreviewUnit] = useState<SizeGuideUnit>(guide?.unitDefault ?? "CM");
  const [fitNotes, setFitNotes] = useState(guide?.fitNotes ?? "");
  const [active, setActive] = useState(guide?.active ?? true);
  const [cols, setCols] = useState<EditableColumn[]>(() => makeInitialColumns(guide));
  const [rows, setRows] = useState<EditableRow[]>(() => makeInitialRows(guide));
  const [dirty, setDirty] = useState(false);
  const [saving, setSaving] = useState(false);
  const [confirmDiscard, setConfirmDiscard] = useState(false);
  const [feedback, setFeedback] = useState<{
    readonly tone: "success" | "warning" | "danger" | "info";
    readonly title: string;
    readonly message: string;
  } | null>(null);

  function markDirty() {
    setDirty(true);
    setFeedback(null);
  }

  function handleRequestClose() {
    if (saving) return;
    if (dirty) {
      setConfirmDiscard(true);
      return;
    }
    onClose();
  }

  function addColumn() {
    if (cols.length >= MAX_SIZE_GUIDE_COLUMNS) return;
    const nextIdx = cols.length + 1;
    const newKey = `dimension_${nextIdx}`;
    setCols((prev) => [
      ...prev,
      { id: `col-${Date.now()}-${nextIdx}`, key: newKey, label: `Dimension ${nextIdx}` },
    ]);
    setRows((prev) => prev.map((r) => ({ ...r, values: { ...r.values, [newKey]: "" } })));
    markDirty();
  }

  function renameColumn(index: number, nextLabel: string) {
    setCols((prev) => prev.map((c, i) => (i === index ? { ...c, label: nextLabel } : c)));
    markDirty();
  }

  function renameColumnKey(index: number, rawKey: string) {
    const oldKey = cols[index]!.key;
    const newKey = toColumnKey(rawKey);
    if (newKey === oldKey) return;
    setCols((prev) => prev.map((c, i) => (i === index ? { ...c, key: newKey } : c)));
    setRows((prev) =>
      prev.map((r) => {
        const nextVals = { ...r.values };
        nextVals[newKey] = nextVals[oldKey] ?? "";
        delete nextVals[oldKey];
        return { ...r, values: nextVals };
      }),
    );
    markDirty();
  }

  function removeColumn(index: number) {
    if (cols.length <= 1) return;
    const removedKey = cols[index]!.key;
    setCols((prev) => prev.filter((_, i) => i !== index));
    setRows((prev) =>
      prev.map((r) => {
        const nextVals = { ...r.values };
        delete nextVals[removedKey];
        return { ...r, values: nextVals };
      }),
    );
    markDirty();
  }

  function addRow() {
    if (rows.length >= MAX_SIZE_GUIDE_ROWS) return;
    const vals: Record<string, string> = {};
    for (const c of cols) vals[c.key] = "";
    setRows((prev) => [
      ...prev,
      { id: `row-${Date.now()}-${prev.length}`, label: "", values: vals },
    ]);
    markDirty();
  }

  function removeRow(index: number) {
    if (rows.length <= 1) return;
    setRows((prev) => prev.filter((_, i) => i !== index));
    markDirty();
  }

  async function handleSubmit(e: FormEvent) {
    e.preventDefault();
    if (readOnly || saving) return;

    const normalizedCode = code.trim().toLowerCase();
    if (!isValidSizeGuideCode(normalizedCode)) {
      setFeedback({
        tone: "danger",
        title: "Invalid code",
        message: "Use 2–64 lowercase ASCII letters, digits, '-' or '_'.",
      });
      return;
    }
    if (!title.trim() || title.trim().length > 160) {
      setFeedback({
        tone: "danger",
        title: "Title required",
        message: "Enter a title (1–160 characters).",
      });
      return;
    }
    const tableResult = validateSizeGuideTable(cols, rows);
    if (!tableResult.ok) {
      setFeedback({
        tone: "danger",
        title: "Invalid measurement table",
        message: tableResult.error,
      });
      return;
    }

    const scope = captureRequestScope();
    const release = beginPendingMutation(tenantId);
    setSaving(true);
    setFeedback(null);
    try {
      if (mode === "create") {
        await createSizeGuide(apiClient, {
          code: normalizedCode,
          title: title.trim(),
          unitDefault,
          measurements: tableResult.measurements,
          ...(fitNotes.trim() ? { fitNotes: fitNotes.trim() } : {}),
          active,
        });
      } else if (guide?.id && typeof guide.version === "number") {
        const clearFitNotes = Boolean(guide.fitNotes && !fitNotes.trim());
        await updateSizeGuide(apiClient, guide.id, guide.version, {
          code: normalizedCode,
          title: title.trim(),
          unitDefault,
          measurements: tableResult.measurements,
          ...(clearFitNotes
            ? { clearFitNotes: true }
            : fitNotes.trim()
              ? { fitNotes: fitNotes.trim() }
              : {}),
          active,
        });
      }
      if (!isScopeCurrent(scope)) return;
      setDirty(false);
      await queryClient.invalidateQueries({
        queryKey: [...merchantQueryKeys.tenant(tenantId).all, "sizeGuides"],
      });
      onClose();
    } catch (err) {
      if (!isScopeCurrent(scope)) return;
      setFeedback({
        tone: isMerchantApiError(err) && err.kind === "PRECONDITION_FAILED" ? "warning" : "danger",
        title:
          isMerchantApiError(err) && err.kind === "PRECONDITION_FAILED"
            ? "Size guide changed elsewhere"
            : "Unable to save size guide",
        message: getMerchantErrorMessage(err),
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
        title={mode === "create" ? "New size guide" : (guide?.title ?? "Size guide")}
        description="Canonical values are saved in the selected default unit. Toggling the preview unit never alters saved measurements."
        className="max-w-4xl"
        footer={
          <Button variant="outline" onClick={handleRequestClose} disabled={saving}>
            Close
          </Button>
        }
      >
        <form onSubmit={(e) => void handleSubmit(e)} className="space-y-5" noValidate>
          {feedback ? (
            <Alert tone={feedback.tone} title={feedback.title}>
              {feedback.message}
            </Alert>
          ) : null}

          <div className="grid gap-3 sm:grid-cols-3">
            <Field label="Template code" required>
              <Input
                value={code}
                maxLength={64}
                disabled={readOnly || saving}
                onChange={(e) => {
                  setCode(e.target.value.toLowerCase());
                  markDirty();
                }}
                placeholder="e.g., standard_tote"
              />
            </Field>
            <Field label="Template title" required>
              <Input
                value={title}
                maxLength={160}
                disabled={readOnly || saving}
                onChange={(e) => {
                  setTitle(e.target.value);
                  markDirty();
                }}
                placeholder="e.g., Tote Dimensions"
              />
            </Field>
            <Field label="Default storage unit" required>
              <Select
                value={unitDefault}
                disabled={readOnly || saving}
                onChange={(e) => {
                  const next = e.target.value as SizeGuideUnit;
                  setUnitDefault(next);
                  setPreviewUnit(next);
                  markDirty();
                }}
              >
                <option value="CM">Centimetres (CM)</option>
                <option value="IN">Inches (IN)</option>
              </Select>
            </Field>
          </div>

          <div className="space-y-2">
            <div className="flex flex-wrap items-center justify-between gap-2">
              <p className="text-sm font-semibold text-ink">
                Canonical measurement table ({unitDefault.toLowerCase()})
              </p>
              {!readOnly ? (
                <div className="flex flex-wrap gap-2">
                  <Button
                    type="button"
                    variant="outline"
                    size="sm"
                    disabled={cols.length >= MAX_SIZE_GUIDE_COLUMNS || saving}
                    onClick={addColumn}
                  >
                    Add column
                  </Button>
                  <Button
                    type="button"
                    variant="outline"
                    size="sm"
                    disabled={rows.length >= MAX_SIZE_GUIDE_ROWS || saving}
                    onClick={addRow}
                  >
                    Add row
                  </Button>
                </div>
              ) : null}
            </div>

            <div className="w-full overflow-x-auto rounded-[8px] border border-border">
              <table className="w-full min-w-[520px] border-collapse text-left text-sm">
                <caption className="sr-only">Editable canonical measurement table</caption>
                <thead className="border-b border-border bg-surface-subtle">
                  <tr>
                    <th scope="col" className="px-3 py-2 text-xs font-semibold text-ink-muted">
                      Size / Label
                    </th>
                    {cols.map((col, ci) => (
                      <th key={col.id} scope="col" className="px-2 py-2 align-top">
                        <div className="space-y-1">
                          <Input
                            aria-label={`Column ${ci + 1} label`}
                            className="min-h-8 py-1 text-xs"
                            value={col.label}
                            disabled={readOnly || saving}
                            onChange={(e) => renameColumn(ci, e.target.value)}
                          />
                          <div className="flex items-center gap-1">
                            <Input
                              aria-label={`Column ${ci + 1} key`}
                              className="min-h-7 py-0.5 font-mono text-[11px]"
                              value={col.key}
                              disabled={readOnly || saving}
                              onChange={(e) => renameColumnKey(ci, e.target.value)}
                            />
                            {!readOnly && cols.length > 1 ? (
                              <Button
                                type="button"
                                variant="ghost"
                                size="sm"
                                aria-label={`Remove column ${col.label || col.key}`}
                                disabled={saving}
                                onClick={() => removeColumn(ci)}
                              >
                                <Trash2 className="h-3.5 w-3.5 text-danger" aria-hidden="true" />
                              </Button>
                            ) : null}
                          </div>
                        </div>
                      </th>
                    ))}
                    {!readOnly ? (
                      <th
                        scope="col"
                        className="w-10 px-2 py-2 text-xs font-semibold text-ink-muted"
                      >
                        <span className="sr-only">Row actions</span>
                      </th>
                    ) : null}
                  </tr>
                </thead>
                <tbody className="divide-y divide-border bg-surface">
                  {rows.map((row, ri) => (
                    <tr key={row.id}>
                      <th scope="row" className="px-2 py-2 font-normal">
                        <Input
                          aria-label={`Row ${ri + 1} label`}
                          className="min-h-8 py-1 text-xs font-medium"
                          value={row.label}
                          disabled={readOnly || saving}
                          placeholder="e.g., M"
                          onChange={(e) => {
                            const val = e.target.value;
                            setRows((prev) =>
                              prev.map((r, i) => (i === ri ? { ...r, label: val } : r)),
                            );
                            markDirty();
                          }}
                        />
                      </th>
                      {cols.map((col) => (
                        <td key={col.id} className="px-2 py-2">
                          <Input
                            type="text"
                            inputMode="decimal"
                            aria-label={`${row.label || `Row ${ri + 1}`} ${col.label || col.key} (${unitDefault.toLowerCase()})`}
                            className="cos-tabular min-h-8 py-1 text-xs"
                            value={row.values[col.key] ?? ""}
                            disabled={readOnly || saving}
                            placeholder="0"
                            onChange={(e) => {
                              const val = e.target.value;
                              setRows((prev) =>
                                prev.map((r, i) =>
                                  i === ri ? { ...r, values: { ...r.values, [col.key]: val } } : r,
                                ),
                              );
                              markDirty();
                            }}
                          />
                        </td>
                      ))}
                      {!readOnly ? (
                        <td className="px-2 py-2 text-center">
                          <Button
                            type="button"
                            variant="ghost"
                            size="sm"
                            aria-label={`Remove row ${row.label || ri + 1}`}
                            disabled={rows.length <= 1 || saving}
                            onClick={() => removeRow(ri)}
                          >
                            <Trash2 className="h-3.5 w-3.5 text-danger" aria-hidden="true" />
                          </Button>
                        </td>
                      ) : null}
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          </div>

          <div className="space-y-2 rounded-[8px] border border-border bg-surface-subtle/40 p-3">
            <div className="flex flex-wrap items-center justify-between gap-2">
              <p className="text-xs font-semibold uppercase tracking-[0.04em] text-ink-muted">
                Shopper preview (read-only conversion: 1 in = 2.54 cm, HALF_UP)
              </p>
              <div
                role="radiogroup"
                aria-label="Preview measurement unit"
                className="inline-flex rounded-[6px] border border-border bg-surface p-0.5"
              >
                {(["CM", "IN"] as const).map((u) => (
                  <button
                    key={u}
                    type="button"
                    role="radio"
                    aria-checked={previewUnit === u}
                    onClick={() => setPreviewUnit(u)}
                    className={`rounded-[4px] px-2.5 py-1 text-xs font-semibold ${
                      previewUnit === u
                        ? "bg-accent text-on-accent"
                        : "text-ink-muted hover:text-ink"
                    }`}
                  >
                    {u.toLowerCase()}
                  </button>
                ))}
              </div>
            </div>
            <div className="w-full overflow-x-auto">
              <table className="w-full border-collapse text-left text-xs">
                <thead className="border-b border-border">
                  <tr>
                    <th scope="col" className="px-2 py-1.5 font-semibold text-ink-muted">
                      Size
                    </th>
                    {cols.map((c) => (
                      <th
                        key={c.id}
                        scope="col"
                        className="px-2 py-1.5 font-semibold text-ink-muted"
                      >
                        {c.label || c.key} ({previewUnit.toLowerCase()})
                      </th>
                    ))}
                  </tr>
                </thead>
                <tbody className="divide-y divide-border">
                  {rows.map((r) => (
                    <tr key={r.id}>
                      <th scope="row" className="px-2 py-1.5 font-medium text-ink">
                        {r.label || "—"}
                      </th>
                      {cols.map((c) => {
                        const raw = Number((r.values[c.key] ?? "").trim());
                        const converted =
                          Number.isFinite(raw) && raw > 0
                            ? convertSizeGuideMeasurement(raw, unitDefault, previewUnit)
                            : null;
                        return (
                          <td key={c.id} className="cos-tabular px-2 py-1.5 text-ink-muted">
                            {formatSizeGuideValue(converted)}
                          </td>
                        );
                      })}
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          </div>

          <Field label="Fit / measurement notes">
            <Textarea
              value={fitNotes}
              maxLength={1000}
              rows={2}
              disabled={readOnly || saving}
              onChange={(e) => {
                setFitNotes(e.target.value);
                markDirty();
              }}
              placeholder="Optional guidance for shoppers…"
            />
          </Field>

          <div className="flex flex-wrap items-center justify-between gap-2">
            <Checkbox
              checked={active}
              disabled={readOnly || saving}
              onChange={(e) => {
                setActive(e.target.checked);
                markDirty();
              }}
              label="Active size guide template"
              description="Inactive templates cannot be newly assigned to published products."
            />
            {!readOnly ? (
              <Button type="submit" variant="primary" size="sm" loading={saving}>
                {mode === "create" ? "Create size guide" : "Save size guide"}
              </Button>
            ) : null}
          </div>
        </form>
      </Dialog>

      <ConfirmDialog
        open={confirmDiscard}
        onClose={() => setConfirmDiscard(false)}
        onConfirm={() => {
          setConfirmDiscard(false);
          onClose();
        }}
        title="Discard unsaved size guide changes?"
        description="Closing will discard your unsaved measurement table edits."
        confirmLabel="Discard and close"
        destructive
      />
    </>
  );
}
