import { type FormEvent, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import type { AttributeResponse } from "@commerceos/api-client";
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
import { getMerchantErrorMessage } from "../../../lib/api/errors";
import { merchantQueryKeys } from "../../../lib/query/query-keys";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import {
  addCatalogAttributeValue,
  createCatalogAttribute,
  listCatalogAttributes,
  updateCatalogAttribute,
} from "../api/catalog-api";
import { isValidAttributeCode } from "../validation/catalog-validation";

type AttrType = NonNullable<AttributeResponse["type"]>;

const ATTRIBUTE_TYPES: readonly { readonly value: AttrType; readonly label: string }[] = [
  { value: "SELECT", label: "Select (multi-choice)" },
  { value: "TEXT", label: "Text (single value)" },
  { value: "NUMBER", label: "Number (single value)" },
  { value: "BOOLEAN", label: "Boolean (single value)" },
];

export interface AttributeManagerDialogProps {
  readonly open: boolean;
  readonly onClose: () => void;
  readonly tenantId: string;
  readonly readOnly: boolean;
}

export function AttributeManagerDialog({
  open,
  onClose,
  tenantId,
  readOnly,
}: AttributeManagerDialogProps) {
  const { apiClient } = useMerchantRuntime();
  const { captureRequestScope, isScopeCurrent, beginPendingMutation } = useMerchantWorkspace();
  const queryClient = useQueryClient();

  const [code, setCode] = useState("");
  const [label, setLabel] = useState("");
  const [type, setType] = useState<AttrType>("SELECT");
  const [variantAxis, setVariantAxis] = useState(false);
  const [filterable, setFilterable] = useState(true);
  const [initialValuesText, setInitialValuesText] = useState("");

  const [addingValueFor, setAddingValueFor] = useState<string | null>(null);
  const [newValCode, setNewValCode] = useState("");
  const [newValLabel, setNewValLabel] = useState("");

  const [saving, setSaving] = useState(false);
  const [errorMsg, setErrorMsg] = useState<string | null>(null);
  const [successMsg, setSuccessMsg] = useState<string | null>(null);

  const attrsQuery = useQuery({
    queryKey: [...merchantQueryKeys.tenant(tenantId).all, "attributes", "list"] as const,
    queryFn: ({ signal }) => listCatalogAttributes(apiClient, { limit: 100 }, signal),
    enabled: open && Boolean(tenantId),
  });

  const attributes = attrsQuery.data?.items ?? [];

  async function refreshAttributes() {
    await queryClient.invalidateQueries({
      queryKey: [...merchantQueryKeys.tenant(tenantId).all, "attributes"],
    });
    await queryClient.invalidateQueries({
      queryKey: merchantQueryKeys.tenant(tenantId).products(),
    });
  }

  async function handleCreateAttribute(event: FormEvent) {
    event.preventDefault();
    if (readOnly || saving || !tenantId) return;

    if (!isValidAttributeCode(code)) {
      setErrorMsg("Attribute code must be 1–64 lowercase ASCII letters, digits, '-' or '_'.");
      return;
    }
    if (!label.trim()) {
      setErrorMsg("Attribute label is required.");
      return;
    }

    const parsedValues = initialValuesText
      .split(",")
      .map((item) => item.trim())
      .filter(Boolean)
      .map((entry, idx) => {
        const valCode = entry
          .toLowerCase()
          .replace(/[^a-z0-9_-]+/g, "-")
          .replace(/^-+|-+$/g, "")
          .slice(0, 64);
        return { code: valCode || `opt-${idx + 1}`, label: entry, sortOrder: idx };
      });

    const scope = captureRequestScope();
    const release = beginPendingMutation(tenantId);
    setSaving(true);
    setErrorMsg(null);
    setSuccessMsg(null);
    try {
      await createCatalogAttribute(apiClient, {
        code: code.trim().toLowerCase(),
        label: label.trim(),
        type,
        filterable,
        variantAxis,
        ...(parsedValues.length > 0 ? { values: parsedValues } : {}),
      });
      if (!isScopeCurrent(scope)) return;
      setCode("");
      setLabel("");
      setInitialValuesText("");
      setVariantAxis(false);
      setSuccessMsg("Attribute created.");
      await refreshAttributes();
    } catch (err) {
      if (!isScopeCurrent(scope)) return;
      setErrorMsg(getMerchantErrorMessage(err));
    } finally {
      release();
      setSaving(false);
    }
  }

  async function handleToggleAxis(attr: AttributeResponse) {
    if (readOnly || saving || !attr.id || typeof attr.version !== "number") return;
    const scope = captureRequestScope();
    const release = beginPendingMutation(tenantId);
    setSaving(true);
    setErrorMsg(null);
    setSuccessMsg(null);
    try {
      await updateCatalogAttribute(apiClient, attr.id, attr.version, {
        variantAxis: !attr.variantAxis,
      });
      if (!isScopeCurrent(scope)) return;
      setSuccessMsg(`Updated "${attr.label}".`);
      await refreshAttributes();
    } catch (err) {
      if (!isScopeCurrent(scope)) return;
      setErrorMsg(getMerchantErrorMessage(err));
    } finally {
      release();
      setSaving(false);
    }
  }

  async function handleAddValue(event: FormEvent, attributeId: string) {
    event.preventDefault();
    if (readOnly || saving) return;
    if (!isValidAttributeCode(newValCode)) {
      setErrorMsg("Option value code must use lowercase letters, digits, '-' or '_'.");
      return;
    }
    if (!newValLabel.trim()) {
      setErrorMsg("Option value label is required.");
      return;
    }
    const scope = captureRequestScope();
    const release = beginPendingMutation(tenantId);
    setSaving(true);
    setErrorMsg(null);
    setSuccessMsg(null);
    try {
      await addCatalogAttributeValue(apiClient, attributeId, {
        code: newValCode.trim().toLowerCase(),
        label: newValLabel.trim(),
        sortOrder: 0,
      });
      if (!isScopeCurrent(scope)) return;
      setAddingValueFor(null);
      setNewValCode("");
      setNewValLabel("");
      setSuccessMsg("Option value added.");
      await refreshAttributes();
    } catch (err) {
      if (!isScopeCurrent(scope)) return;
      setErrorMsg(getMerchantErrorMessage(err));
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
          setErrorMsg(null);
          setSuccessMsg(null);
          setAddingValueFor(null);
          onClose();
        }
      }}
      title="Workspace attributes"
      description="Create domain-neutral attributes for variant axes (e.g., Size, Color, Finish, Capacity) or descriptive specs (e.g., Material, Care, Fit)."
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
          <Alert tone="danger" title="Attribute error">
            {errorMsg}
          </Alert>
        ) : null}

        {!readOnly ? (
          <form
            onSubmit={(e) => void handleCreateAttribute(e)}
            className="space-y-3 rounded-[8px] border border-border bg-surface-subtle/50 p-4"
            noValidate
          >
            <h3 className="text-sm font-semibold text-ink">New attribute</h3>
            <div className="grid gap-3 sm:grid-cols-3">
              <Field label="Code" required>
                <Input
                  value={code}
                  maxLength={64}
                  disabled={saving}
                  onChange={(e) => setCode(e.target.value.toLowerCase())}
                  placeholder="e.g., material"
                />
              </Field>
              <Field label="Label" required>
                <Input
                  value={label}
                  maxLength={120}
                  disabled={saving}
                  onChange={(e) => setLabel(e.target.value)}
                  placeholder="e.g., Material"
                />
              </Field>
              <Field label="Type" required>
                <Select
                  value={type}
                  disabled={saving}
                  onChange={(e) => setType(e.target.value as AttrType)}
                >
                  {ATTRIBUTE_TYPES.map((opt) => (
                    <option key={opt.value} value={opt.value}>
                      {opt.label}
                    </option>
                  ))}
                </Select>
              </Field>
            </div>
            <Field
              label="Initial option values (optional)"
              description="Comma-separated labels, e.g., Cotton, Linen, Merino Wool"
            >
              <Input
                value={initialValuesText}
                disabled={saving}
                onChange={(e) => setInitialValuesText(e.target.value)}
                placeholder="S, M, L, XL"
              />
            </Field>
            <div className="flex flex-wrap items-center justify-between gap-3">
              <div className="flex flex-wrap gap-4">
                <Checkbox
                  checked={variantAxis}
                  disabled={saving}
                  onChange={(e) => setVariantAxis(e.target.checked)}
                  label="Variant axis"
                />
                <Checkbox
                  checked={filterable}
                  disabled={saving}
                  onChange={(e) => setFilterable(e.target.checked)}
                  label="Storefront filterable"
                />
              </div>
              <Button type="submit" variant="primary" size="sm" loading={saving}>
                Create attribute
              </Button>
            </div>
          </form>
        ) : null}

        {attrsQuery.isLoading ? (
          <div className="space-y-2">
            <Skeleton className="h-12 w-full" />
            <Skeleton className="h-12 w-full" />
          </div>
        ) : attrsQuery.isError ? (
          <ErrorState
            title="Unable to load attributes"
            description={getMerchantErrorMessage(attrsQuery.error)}
            action={
              <Button variant="outline" size="sm" onClick={() => void attrsQuery.refetch()}>
                Retry
              </Button>
            }
          />
        ) : attributes.length === 0 ? (
          <EmptyState
            title="No attributes yet"
            description="Create descriptive or variant-axis attributes above."
          />
        ) : (
          <div className="divide-y divide-border rounded-[8px] border border-border">
            {attributes.map((attr) => {
              const attrId = attr.id ?? "";
              return (
                <div key={attrId} className="space-y-2.5 px-4 py-3 text-sm">
                  <div className="flex flex-wrap items-center justify-between gap-2">
                    <div className="min-w-0">
                      <div className="flex flex-wrap items-center gap-2">
                        <span className="font-medium text-ink">{attr.label}</span>
                        <Badge tone={attr.variantAxis ? "info" : "neutral"}>
                          {attr.variantAxis ? "Variant axis" : "Descriptive"}
                        </Badge>
                        {attr.filterable ? <Badge tone="success">Filterable</Badge> : null}
                      </div>
                      <p className="font-mono text-xs text-ink-muted">
                        {attr.code} · {attr.type} · v{attr.version}
                      </p>
                    </div>
                    {!readOnly && attrId ? (
                      <div className="flex flex-wrap gap-1.5">
                        <Button
                          variant="outline"
                          size="sm"
                          disabled={saving}
                          onClick={() => void handleToggleAxis(attr)}
                        >
                          {attr.variantAxis ? "Make descriptive" : "Make variant axis"}
                        </Button>
                        <Button
                          variant="ghost"
                          size="sm"
                          onClick={() => {
                            setAddingValueFor(addingValueFor === attrId ? null : attrId);
                            setNewValCode("");
                            setNewValLabel("");
                          }}
                        >
                          Add value
                        </Button>
                      </div>
                    ) : null}
                  </div>
                  <div className="flex flex-wrap gap-1.5">
                    {(attr.values ?? []).length > 0 ? (
                      (attr.values ?? []).map((val) => (
                        <Badge key={val.id} tone="neutral">
                          {val.label} ({val.code})
                        </Badge>
                      ))
                    ) : (
                      <span className="text-xs text-ink-muted">No option values yet.</span>
                    )}
                  </div>
                  {addingValueFor === attrId && !readOnly ? (
                    <form
                      onSubmit={(e) => void handleAddValue(e, attrId)}
                      className="flex flex-wrap items-end gap-2 rounded-[6px] border border-border bg-surface-subtle/50 p-3"
                    >
                      <div className="min-w-[120px] flex-1">
                        <Field label="Value code" required>
                          <Input
                            value={newValCode}
                            onChange={(e) => setNewValCode(e.target.value.toLowerCase())}
                            placeholder="e.g., xs"
                          />
                        </Field>
                      </div>
                      <div className="min-w-[140px] flex-1">
                        <Field label="Label" required>
                          <Input
                            value={newValLabel}
                            onChange={(e) => setNewValLabel(e.target.value)}
                            placeholder="e.g., Extra Small"
                          />
                        </Field>
                      </div>
                      <Button type="submit" variant="primary" size="sm" loading={saving}>
                        Save value
                      </Button>
                    </form>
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
