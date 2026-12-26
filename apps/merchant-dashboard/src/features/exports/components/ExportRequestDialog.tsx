import { useRef, useState } from "react";
import { useQuery } from "@tanstack/react-query";
import type {
  CreateMerchantExportRequest,
  MerchantExportJobResponse,
} from "@commerceos/api-client";
import { Alert, Button, Dialog, Field, Input, Select } from "@commerceos/ui";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { getMerchantErrorMessage, isMerchantApiError } from "../../../lib/api/errors";
import { merchantQueryKeys } from "../../../lib/query/query-keys";
import {
  ANALYTICS_DEFAULT_TIMEZONE,
  ANALYTICS_MAX_QUERY_DAYS,
  ANALYTICS_TIMEZONE_OPTIONS,
  resolvePresetRange,
  validateAnalyticsDateRange,
} from "../../analytics/analytics-format";
import type { AnalyticsTimezoneValue } from "../../analytics/api/analytics-api";
import { useStepUp } from "../../mfa/StepUpContext";
import { createPermissionEvaluator } from "../../permissions/permissions";
import { listStockLocations } from "../../returns/api/returns-api";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import { createExportJob, type ExportJobTypeValue } from "../api/exports-api";
import {
  createExportIdempotencyKey,
  EXPORT_ARTIFACT_TTL_HOURS,
  EXPORT_MAX_BYTES_LIMIT,
  EXPORT_MAX_ROWS_LIMIT,
  EXPORT_SIGNED_URL_TTL_MINUTES,
  EXPORT_TYPE_OPTIONS,
  isUncertainExportFailure,
} from "../exports-format";

const UUID_PATTERN = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

export function ExportRequestDialog({
  open,
  onClose,
  onCreated,
  onRefreshRequested,
  initialType = "SALES",
  initialStartDate,
  initialEndDate,
  initialTimezone = ANALYTICS_DEFAULT_TIMEZONE,
}: {
  readonly open: boolean;
  readonly onClose: () => void;
  readonly onCreated: (job: MerchantExportJobResponse) => void;
  readonly onRefreshRequested: () => void;
  readonly initialType?: ExportJobTypeValue;
  readonly initialStartDate?: string;
  readonly initialEndDate?: string;
  readonly initialTimezone?: AnalyticsTimezoneValue;
}) {
  const { apiClient } = useMerchantRuntime();
  const {
    activeTenantId,
    activeWorkspace,
    status: workspaceStatus,
    captureRequestScope,
    isScopeCurrent,
    beginPendingMutation,
  } = useMerchantWorkspace();
  const { requestStepUp } = useStepUp();
  const tenantId = activeTenantId ?? "";

  const evaluator = createPermissionEvaluator(activeWorkspace, workspaceStatus === "ready");
  const canReadLocations = evaluator.hasAnyPermission([
    "INVENTORY_MANAGE",
    "INVENTORY_FULFILMENT_ADJUST",
    "ORDER_FULFIL_SHIP",
  ]);

  const initialRange = resolvePresetRange("LAST_30_DAYS", initialTimezone);
  const [exportType, setExportType] = useState<ExportJobTypeValue>(initialType);
  const [timezone, setTimezone] = useState<AnalyticsTimezoneValue>(initialTimezone);
  const [startDate, setStartDate] = useState(initialStartDate ?? initialRange.startDate);
  const [endDate, setEndDate] = useState(initialEndDate ?? initialRange.endDate);
  const [locationId, setLocationId] = useState("");
  const [lowStockOnly, setLowStockOnly] = useState(false);

  const [pending, setPending] = useState(false);
  const [uncertain, setUncertain] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const inFlight = useRef(false);
  const idempotencyKeyRef = useRef<string>(createExportIdempotencyKey());

  const locationsQuery = useQuery({
    queryKey: merchantQueryKeys.tenant(tenantId).stockLocations(),
    queryFn: ({ signal }) => listStockLocations(apiClient, true, signal),
    enabled: Boolean(open && tenantId && exportType === "INVENTORY" && canReadLocations),
    retry: false,
  });

  if (!open) return null;

  const selectedMeta =
    EXPORT_TYPE_OPTIONS.find((opt) => opt.value === exportType) ?? EXPORT_TYPE_OPTIONS[0]!;
  const locations = locationsQuery.data ?? [];

  function resetIdempotencyIfClean() {
    if (!uncertain) {
      idempotencyKeyRef.current = createExportIdempotencyKey();
    }
  }

  async function submitWithPayload(payload: CreateMerchantExportRequest) {
    const scope = captureRequestScope();
    const release = beginPendingMutation(tenantId);
    inFlight.current = true;
    setPending(true);
    try {
      let created: MerchantExportJobResponse;
      try {
        created = await createExportJob(apiClient, payload, idempotencyKeyRef.current);
      } catch (firstErr) {
        if (!isScopeCurrent(scope)) return;
        if (isMerchantApiError(firstErr) && firstErr.code === "MFA_STEP_UP_REQUIRED") {
          const outcome = await requestStepUp({
            reason: "Confirm your identity to queue a CSV export job.",
            requiredPermission: "FINANCE_EXPORT",
            forceFresh: true,
          });
          if (!isScopeCurrent(scope)) return;
          if (!outcome.ok) {
            setError(
              outcome.reason === "CANCELLED"
                ? "Identity verification cancelled — no export job was created."
                : "Identity verification could not be completed. No export job was created.",
            );
            return;
          }
          created = await createExportJob(apiClient, payload, idempotencyKeyRef.current);
        } else {
          throw firstErr;
        }
      }
      if (!isScopeCurrent(scope)) return;
      idempotencyKeyRef.current = createExportIdempotencyKey();
      setUncertain(false);
      onCreated(created);
      onClose();
    } catch (caught) {
      if (!isScopeCurrent(scope)) return;
      if (isMerchantApiError(caught) && isUncertainExportFailure(caught)) {
        setUncertain(true);
        setError(
          "The server response was interrupted. Refresh export job history before creating another job — retrying uses the same idempotency key to avoid duplicates.",
        );
      } else {
        setError(getMerchantErrorMessage(caught));
      }
    } finally {
      release();
      inFlight.current = false;
      if (isScopeCurrent(scope)) setPending(false);
    }
  }

  function handleSubmit() {
    if (inFlight.current) return;
    setError(null);

    if (selectedMeta.requiresDateRange) {
      const check = validateAnalyticsDateRange(startDate, endDate);
      if (!check.ok) {
        setError(check.error);
        return;
      }
      const payload: CreateMerchantExportRequest = {
        type: exportType,
        startDate,
        endDate,
        timezone,
      };
      void submitWithPayload(payload);
      return;
    }

    const trimmedLoc = locationId.trim();
    if (trimmedLoc && !UUID_PATTERN.test(trimmedLoc)) {
      setError("Stock location ID must be a valid UUID.");
      return;
    }
    const payload: CreateMerchantExportRequest = {
      type: "INVENTORY",
      timezone,
      ...(trimmedLoc ? { locationId: trimmedLoc } : {}),
      ...(lowStockOnly ? { lowStockOnly: true } : {}),
    };
    void submitWithPayload(payload);
  }

  return (
    <Dialog
      open={open}
      onClose={() => {
        if (!pending) onClose();
      }}
      title="Request CSV export"
      description="Export jobs run asynchronously on the worker pool and store formula-safe CSV artifacts privately. Fresh step-up MFA is required to queue an export."
      footer={
        <>
          <Button variant="outline" onClick={onClose} disabled={pending}>
            Cancel
          </Button>
          {uncertain ? (
            <Button
              variant="outline"
              disabled={pending}
              onClick={() => {
                onRefreshRequested();
                onClose();
              }}
            >
              Refresh job history
            </Button>
          ) : null}
          <Button onClick={handleSubmit} loading={pending}>
            {uncertain ? "Retry same request" : "Queue export"}
          </Button>
        </>
      }
    >
      <div className="space-y-4">
        {error ? (
          <Alert tone={uncertain ? "warning" : "danger"} title="Could not queue export">
            {error}
          </Alert>
        ) : null}

        <Field label="Export category" required description={selectedMeta.description}>
          <Select
            aria-label="Export category"
            value={exportType}
            disabled={pending || uncertain}
            onChange={(e) => {
              setExportType(e.target.value as ExportJobTypeValue);
              setError(null);
              resetIdempotencyIfClean();
            }}
          >
            {EXPORT_TYPE_OPTIONS.map((opt) => (
              <option key={opt.value} value={opt.value}>
                {opt.label}
              </option>
            ))}
          </Select>
        </Field>

        <Field
          label="Reporting timezone"
          required
          description="Applies to reporting day boundaries (SALES/TAX) or snapshot metadata (INVENTORY)."
        >
          <Select
            aria-label="Export timezone"
            value={timezone}
            disabled={pending || uncertain}
            onChange={(e) => {
              setTimezone(e.target.value as AnalyticsTimezoneValue);
              resetIdempotencyIfClean();
            }}
          >
            {ANALYTICS_TIMEZONE_OPTIONS.map((tz) => (
              <option key={tz.value} value={tz.value}>
                {tz.label}
              </option>
            ))}
          </Select>
        </Field>

        {selectedMeta.requiresDateRange ? (
          <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
            <Field label="Start date" required>
              <Input
                type="date"
                value={startDate}
                disabled={pending || uncertain}
                onChange={(e) => {
                  setStartDate(e.target.value);
                  resetIdempotencyIfClean();
                }}
              />
            </Field>
            <Field label="End date" required>
              <Input
                type="date"
                value={endDate}
                disabled={pending || uncertain}
                onChange={(e) => {
                  setEndDate(e.target.value);
                  resetIdempotencyIfClean();
                }}
              />
            </Field>
          </div>
        ) : (
          <div className="space-y-3 rounded-[8px] border border-border bg-surface-subtle/40 p-3">
            <p className="text-xs text-ink-muted">
              Inventory exports capture a point-in-time snapshot — sales date ranges do not apply.
            </p>
            {canReadLocations ? (
              <Field label="Stock location (optional)">
                <Select
                  aria-label="Stock location"
                  value={locationId}
                  disabled={pending || uncertain}
                  onChange={(e) => {
                    setLocationId(e.target.value);
                    resetIdempotencyIfClean();
                  }}
                >
                  <option value="">All active locations</option>
                  {locations.map((loc) => (
                    <option key={loc.id} value={loc.id}>
                      {loc.name ?? loc.id}
                    </option>
                  ))}
                </Select>
              </Field>
            ) : (
              <Field label="Stock location UUID (optional)">
                <Input
                  value={locationId}
                  disabled={pending || uncertain}
                  className="font-mono text-xs"
                  placeholder="Leave blank for all locations"
                  onChange={(e) => {
                    setLocationId(e.target.value);
                    resetIdempotencyIfClean();
                  }}
                />
              </Field>
            )}
            <label className="flex items-center gap-2 text-sm text-ink">
              <input
                type="checkbox"
                className="h-4 w-4 rounded border-border"
                checked={lowStockOnly}
                disabled={pending || uncertain}
                onChange={(e) => {
                  setLowStockOnly(e.target.checked);
                  resetIdempotencyIfClean();
                }}
              />
              <span>Low-stock SKUs only</span>
            </label>
          </div>
        )}

        <Alert tone="info" title="Async processing & limits">
          Max {EXPORT_MAX_ROWS_LIMIT.toLocaleString("en-IN")} rows · Max{" "}
          {EXPORT_MAX_BYTES_LIMIT / (1024 * 1024)} MiB · Max {ANALYTICS_MAX_QUERY_DAYS} days (
          SALES/TAX) · Artifacts expire after {EXPORT_ARTIFACT_TTL_HOURS} hours (signed download
          links expire in {EXPORT_SIGNED_URL_TTL_MINUTES} minutes and require step-up MFA).
        </Alert>
      </div>
    </Dialog>
  );
}
