import { useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { ArrowRight, CheckCircle2, CircleAlert, Clock, Play, RefreshCw } from "lucide-react";
import { Link } from "react-router";
import type {
  MerchantOnboardingReadinessResponse,
  TestCheckoutResultResponse,
} from "@commerceos/api-client";
import {
  Alert,
  Badge,
  Button,
  Checkbox,
  EmptyState,
  ErrorState,
  Field,
  Input,
  Select,
  Skeleton,
} from "@commerceos/ui";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { PageHeader, SurfaceCard } from "../../../components/layout/PagePrimitives";
import { getMerchantErrorMessage, isMerchantApiError } from "../../../lib/api/errors";
import { merchantQueryKeys } from "../../../lib/query/query-keys";
import { formatMinorInr } from "../../catalog/validation/catalog-money";
import { useStepUp } from "../../mfa/StepUpContext";
import { formatIstTimestamp } from "../../staff/validation/staff-validation";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import { getOnboardingReadiness, runIsolatedTestCheckout } from "../api/onboarding-api";

const PIN_PATTERN = /^[1-9][0-9]{5}$/;

function statusBadge(status?: string): {
  readonly label: string;
  readonly tone: "success" | "info" | "warning" | "danger" | "neutral";
} {
  switch (status) {
    case "VERIFIED":
      return { label: "Verified", tone: "success" };
    case "COMPLETE":
      return { label: "Complete", tone: "success" };
    case "CONFIGURED":
      return { label: "Configured", tone: "info" };
    case "INCOMPLETE":
      return { label: "Incomplete", tone: "warning" };
    case "BLOCKED":
      return { label: "Blocked", tone: "danger" };
    default:
      return { label: "Not started", tone: "neutral" };
  }
}

function StatusIcon({ status }: { readonly status?: string }) {
  if (status === "COMPLETE" || status === "VERIFIED") {
    return <CheckCircle2 className="h-4 w-4 shrink-0 text-success" aria-hidden="true" />;
  }
  if (status === "BLOCKED" || status === "INCOMPLETE") {
    return <CircleAlert className="h-4 w-4 shrink-0 text-warning" aria-hidden="true" />;
  }
  return <Clock className="h-4 w-4 shrink-0 text-ink-muted" aria-hidden="true" />;
}

function createIdempotencyKey(): string {
  if (typeof crypto !== "undefined" && typeof crypto.randomUUID === "function") {
    return `onb-test-${crypto.randomUUID()}`;
  }
  return `onb-test-${Date.now()}-${Math.random().toString(36).slice(2, 10)}`;
}

export function OnboardingPage() {
  const { apiClient } = useMerchantRuntime();
  const { activeTenantId } = useMerchantWorkspace();
  const tenantId = activeTenantId ?? "";

  const readinessQuery = useQuery({
    queryKey: merchantQueryKeys.tenant(tenantId).onboarding(),
    queryFn: ({ signal }) => getOnboardingReadiness(apiClient, signal),
    enabled: Boolean(tenantId),
    staleTime: 0,
    refetchOnMount: "always",
  });

  const data = readinessQuery.data;
  const items = data?.items ?? [];
  const requiredItems = items.filter((item) => item.requiredForPublish);
  const requiredDone = requiredItems.filter(
    (item) => item.status === "COMPLETE" || item.status === "VERIFIED",
  ).length;
  const variants = data?.eligibleTestVariants ?? [];

  return (
    <div className="space-y-6">
      <PageHeader
        title="Onboarding & readiness"
        description="Track live workspace prerequisites and run an isolated TEST-mode checkout without affecting LIVE payments, analytics, tax exports, invoices, shipments, or sellable stock."
        breadcrumbs={[{ label: "Overview", to: "/" }, { label: "Onboarding" }]}
        actions={
          <Button
            variant="outline"
            size="sm"
            onClick={() => void readinessQuery.refetch()}
            disabled={readinessQuery.isFetching}
          >
            <RefreshCw className="h-3.5 w-3.5" aria-hidden="true" />
            Refresh readiness
          </Button>
        }
      />

      <Alert tone="info" title="Publication & external verification boundary">
        Self-serve storefront publication is deferred to <strong>Phase 10A</strong> (platform
        controlled). Passing engineering checks here does not constitute Assisted Pilot or
        commercial launch approval. Real Razorpay sandbox verification remains pending (
        <span className="break-all font-mono text-xs">REAL_RAZORPAY_TEST_VERIFICATION_PENDING</span>
        ).
      </Alert>

      {readinessQuery.isLoading ? (
        <SurfaceCard title="Checking workspace readiness">
          <div className="space-y-3">
            <Skeleton className="h-6 w-48" />
            <Skeleton className="h-14 w-full" />
            <Skeleton className="h-14 w-full" />
          </div>
        </SurfaceCard>
      ) : readinessQuery.isError ? (
        <SurfaceCard title="Readiness unavailable">
          <ErrorState
            title="Could not load onboarding readiness"
            description={getMerchantErrorMessage(readinessQuery.error)}
            action={
              <Button variant="outline" size="sm" onClick={() => void readinessQuery.refetch()}>
                Retry
              </Button>
            }
          />
        </SurfaceCard>
      ) : (
        <>
          {data?.trialSubscription ? (
            <SurfaceCard
              title="Trial & plan status"
              description="Authoritative read-only subscription record initialized during workspace provisioning."
              headerAction={
                <Badge tone={data.trialSubscription.state === "TRIALING" ? "info" : "neutral"}>
                  {data.trialSubscription.state}
                </Badge>
              }
            >
              <dl className="grid grid-cols-1 gap-3 text-xs sm:grid-cols-4">
                <div>
                  <dt className="text-ink-muted">Plan</dt>
                  <dd className="font-semibold text-ink">
                    {data.trialSubscription.planName} ({data.trialSubscription.planCode})
                  </dd>
                </div>
                <div>
                  <dt className="text-ink-muted">Trial started</dt>
                  <dd className="text-ink">
                    {formatIstTimestamp(data.trialSubscription.periodStart)}
                  </dd>
                </div>
                <div>
                  <dt className="text-ink-muted">Trial ends</dt>
                  <dd className="text-ink">
                    {formatIstTimestamp(
                      data.trialSubscription.trialEnd ?? data.trialSubscription.periodEnd,
                    )}
                  </dd>
                </div>
                <div>
                  <dt className="text-ink-muted">Entitlement enforcement</dt>
                  <dd className="break-all font-mono text-[11px] text-ink">
                    {data.trialSubscription.entitlementEnforcementGate}
                  </dd>
                </div>
              </dl>
              <p className="mt-3 text-[11px] text-ink-muted">
                Provisional commercial terms (R-02). No billing charges occur during trial. Plan
                management and billing are deferred to Phase 10D; runtime entitlements remain
                fail-closed until Phase 10E.
              </p>
            </SurfaceCard>
          ) : null}

          <SurfaceCard
            title="Launch checklist"
            description={`${requiredDone} of ${requiredItems.length} required items verified or complete from authoritative PostgreSQL state.`}
            headerAction={
              <Badge tone={data?.allEngineeringChecksReady ? "success" : "warning"}>
                {data?.allEngineeringChecksReady
                  ? "Engineering checks ready"
                  : "Prerequisites incomplete"}
              </Badge>
            }
          >
            <div className="space-y-4">
              <div>
                <div className="mb-1 flex items-center justify-between text-xs text-ink-muted">
                  <span>Required progress</span>
                  <span className="cos-tabular font-medium text-ink">
                    {requiredDone}/{requiredItems.length}
                  </span>
                </div>
                <progress
                  className="h-2 w-full overflow-hidden rounded-full accent-accent"
                  value={requiredDone}
                  max={Math.max(1, requiredItems.length)}
                  aria-label="Required onboarding checklist progress"
                />
              </div>

              <ul className="divide-y divide-border">
                {items.map((item) => {
                  const badge = statusBadge(item.status);
                  return (
                    <li
                      key={item.id}
                      className="flex flex-col gap-3 py-3 sm:flex-row sm:items-start sm:justify-between"
                    >
                      <div className="flex min-w-0 items-start gap-2.5">
                        <div className="mt-0.5">
                          <StatusIcon status={item.status} />
                        </div>
                        <div className="min-w-0 space-y-1">
                          <div className="flex flex-wrap items-center gap-2">
                            <span className="text-sm font-medium text-ink">{item.title}</span>
                            <Badge tone={badge.tone}>{badge.label}</Badge>
                            {!item.requiredForPublish ? (
                              <Badge tone="neutral">Optional</Badge>
                            ) : null}
                          </div>
                          <p className="break-words text-xs text-ink-muted">{item.detail}</p>
                          {item.externalGate ? (
                            <p className="break-all font-mono text-[11px] text-ink-muted">
                              External gate: {item.externalGate}
                            </p>
                          ) : null}
                        </div>
                      </div>
                      {item.actionPath && item.actionPath !== "/onboarding" ? (
                        <Link
                          to={item.actionPath}
                          className="inline-flex min-h-9 shrink-0 items-center gap-1 self-start rounded-[6px] border border-border bg-surface px-3 text-xs font-medium text-ink hover:bg-surface-subtle focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
                        >
                          Configure
                          <ArrowRight className="h-3.5 w-3.5" aria-hidden="true" />
                        </Link>
                      ) : null}
                    </li>
                  );
                })}
              </ul>
            </div>
          </SurfaceCard>

          <SurfaceCard
            title="Isolated TEST checkout runner"
            description="Creates a real is_test=true order against your verified TEST Razorpay connection and releases the temporary stock hold immediately."
            headerAction={<Badge tone="info">MODE: TEST ONLY</Badge>}
          >
            <TestCheckoutRunner
              key={tenantId}
              tenantId={tenantId}
              canRunTestCheckout={Boolean(data?.canRunTestCheckout)}
              sampleServiceablePin={data?.sampleServiceablePin ?? ""}
              variants={variants}
              lastTestOrder={data?.lastTestOrder ?? null}
            />
          </SurfaceCard>
        </>
      )}
    </div>
  );
}

interface TestCheckoutRunnerProps {
  readonly tenantId: string;
  readonly canRunTestCheckout: boolean;
  readonly sampleServiceablePin: string;
  readonly variants: NonNullable<MerchantOnboardingReadinessResponse["eligibleTestVariants"]>;
  readonly lastTestOrder: MerchantOnboardingReadinessResponse["lastTestOrder"] | null;
}

function TestCheckoutRunner({
  tenantId,
  canRunTestCheckout,
  sampleServiceablePin,
  variants,
  lastTestOrder,
}: TestCheckoutRunnerProps) {
  const { apiClient } = useMerchantRuntime();
  const { requestStepUp } = useStepUp();
  const queryClient = useQueryClient();
  const { captureRequestScope, isScopeCurrent, beginPendingMutation } = useMerchantWorkspace();

  const [selectedVariantId, setSelectedVariantId] = useState("");
  const [quantity, setQuantity] = useState("1");
  const [postalCode, setPostalCode] = useState<string | null>(null);
  const [confirmed, setConfirmed] = useState(false);
  const [running, setRunning] = useState(false);
  const [formError, setFormError] = useState<string | null>(null);
  const [runOutcome, setRunOutcome] = useState<{
    readonly tone: "success" | "danger" | "info";
    readonly title: string;
    readonly message: string;
    readonly result?: TestCheckoutResultResponse;
  } | null>(null);

  const effectiveVariantId = selectedVariantId || variants[0]?.variantId || "";
  const effectivePostalCode = postalCode ?? sampleServiceablePin;
  const selectedVariant = variants.find((v) => v.variantId === effectiveVariantId);
  const qtyNum = Number.parseInt(quantity, 10);
  const estimatedSubtotal =
    selectedVariant && Number.isInteger(qtyNum) && qtyNum >= 1 && qtyNum <= 5
      ? (selectedVariant.unitPricePaise ?? 0) * qtyNum
      : 0;

  async function handleRunTestCheckout(event: React.FormEvent) {
    event.preventDefault();
    if (running) return;
    setFormError(null);
    setRunOutcome(null);

    if (!effectiveVariantId) {
      setFormError("Select a published product variant with available inventory.");
      return;
    }
    if (!Number.isInteger(qtyNum) || qtyNum < 1 || qtyNum > 5) {
      setFormError("Quantity must be an integer between 1 and 5.");
      return;
    }
    if (!PIN_PATTERN.test(effectivePostalCode.trim())) {
      setFormError("Enter a valid 6-digit Indian PIN code covered by an active shipping zone.");
      return;
    }
    if (!confirmed) {
      setFormError(
        "Confirm that this executes an isolated TEST checkout without LIVE credentials.",
      );
      return;
    }

    const payload = {
      variantId: effectiveVariantId,
      quantity: qtyNum,
      postalCode: effectivePostalCode.trim(),
    };
    const idempotencyKey = createIdempotencyKey();
    const scope = captureRequestScope();
    const releaseMutation = beginPendingMutation(tenantId);
    setRunning(true);

    try {
      let result: TestCheckoutResultResponse;
      try {
        result = await runIsolatedTestCheckout(apiClient, idempotencyKey, payload);
      } catch (err) {
        if (isMerchantApiError(err) && err.kind === "MFA_STEP_UP_REQUIRED") {
          const outcome = await requestStepUp({
            reason: "Confirm your identity to run an isolated TEST checkout verification.",
            requiredPermission: "INTEGRATIONS_MANAGE",
            forceFresh: true,
          });
          if (!isScopeCurrent(scope)) return;
          if (!outcome.ok) {
            setRunOutcome({
              tone: "info",
              title: "TEST checkout cancelled",
              message: "Step-up verification was cancelled. No test order was created.",
            });
            return;
          }
          result = await runIsolatedTestCheckout(apiClient, idempotencyKey, payload);
        } else {
          throw err;
        }
      }
      if (!isScopeCurrent(scope)) return;
      setConfirmed(false);
      setRunOutcome({
        tone: "success",
        title: "Isolated TEST checkout verified",
        message: `Test order ${result.orderNumber ?? ""} created against TEST mode (${result.providerOrderId ?? ""}). Temporary inventory hold was released automatically.`,
        result,
      });
      void queryClient.invalidateQueries({
        queryKey: merchantQueryKeys.tenant(tenantId).onboarding(),
      });
      void queryClient.invalidateQueries({
        queryKey: merchantQueryKeys.tenant(tenantId).audit(),
      });
    } catch (err) {
      if (!isScopeCurrent(scope)) return;
      setRunOutcome({
        tone: "danger",
        title: "TEST checkout did not succeed",
        message: getMerchantErrorMessage(err),
      });
      void queryClient.invalidateQueries({
        queryKey: merchantQueryKeys.tenant(tenantId).onboarding(),
      });
    } finally {
      releaseMutation();
      if (isScopeCurrent(scope)) setRunning(false);
    }
  }

  return (
    <div className="space-y-4">
      {runOutcome ? (
        <Alert tone={runOutcome.tone} title={runOutcome.title}>
          <p>{runOutcome.message}</p>
          {runOutcome.result ? (
            <dl className="mt-2 grid grid-cols-1 gap-2 text-xs sm:grid-cols-3">
              <div>
                <dt className="font-medium">Order number</dt>
                <dd className="font-mono">{runOutcome.result.orderNumber}</dd>
              </div>
              <div>
                <dt className="font-medium">Total (TEST)</dt>
                <dd className="cos-tabular">
                  {formatMinorInr(runOutcome.result.grandTotalPaise ?? 0)}
                </dd>
              </div>
              <div>
                <dt className="font-medium">Stock hold</dt>
                <dd>{runOutcome.result.reservationReleased ? "Released" : "Pending"}</dd>
              </div>
            </dl>
          ) : null}
        </Alert>
      ) : null}

      {!canRunTestCheckout ? (
        <EmptyState
          title="TEST checkout prerequisites incomplete"
          description="Publish at least one product with stock, configure an active shipping zone, enroll MFA, and verify your TEST Razorpay connection on /payments before running test checkout."
        />
      ) : (
        <form
          onSubmit={(event) => void handleRunTestCheckout(event)}
          noValidate
          className="space-y-4"
        >
          {formError ? (
            <Alert tone="danger" title="Check test checkout inputs">
              {formError}
            </Alert>
          ) : null}

          <div className="grid grid-cols-1 gap-4 md:grid-cols-3">
            <Field
              label="Published product variant"
              id="onb-test-variant"
              required
              className="md:col-span-2"
            >
              <Select
                value={effectiveVariantId}
                onChange={(e) => {
                  setSelectedVariantId(e.target.value);
                  setFormError(null);
                }}
              >
                {variants.map((v) => (
                  <option key={v.variantId} value={v.variantId}>
                    {v.productTitle} — {v.sku} ({formatMinorInr(v.unitPricePaise ?? 0)},{" "}
                    {v.availableQty} avail.)
                  </option>
                ))}
              </Select>
            </Field>

            <Field label="Quantity (1–5)" id="onb-test-qty" required>
              <Input
                type="number"
                min={1}
                max={5}
                value={quantity}
                onChange={(e) => {
                  setQuantity(e.target.value);
                  setFormError(null);
                }}
              />
            </Field>
          </div>

          <div className="grid grid-cols-1 gap-4 md:grid-cols-2">
            <Field
              label="Test shipping PIN code"
              id="onb-test-pin"
              required
              description={
                sampleServiceablePin
                  ? `Example active zone PIN: ${sampleServiceablePin}`
                  : "Must match an active shipping zone."
              }
            >
              <Input
                value={effectivePostalCode}
                onChange={(e) => {
                  setPostalCode(e.target.value);
                  setFormError(null);
                }}
                maxLength={6}
                inputMode="numeric"
                placeholder="560001"
                className="font-mono"
              />
            </Field>
            <div className="rounded-[6px] border border-border bg-surface-subtle p-3 text-xs text-ink-muted">
              <div className="font-semibold text-ink">Estimated merchandise subtotal</div>
              <div className="cos-tabular mt-1 text-base font-semibold text-ink">
                {formatMinorInr(estimatedSubtotal)}
              </div>
              <p className="mt-1">
                Authoritative shipping and grand total are computed server-side during the TEST run.
                Never charges a real payment method.
              </p>
            </div>
          </div>

          <Checkbox
            checked={confirmed}
            onChange={(e) => {
              setConfirmed(e.target.checked);
              setFormError(null);
            }}
            label="I confirm this runs an isolated TEST order without LIVE credentials"
            description="Excluded from analytics, SALES/TAX exports, invoices, shipments, and customer emails. Step-up MFA is required."
          />

          <div className="flex justify-end">
            <Button type="submit" variant="primary" loading={running}>
              <Play className="h-4 w-4" aria-hidden="true" />
              Run isolated TEST checkout
            </Button>
          </div>
        </form>
      )}

      {lastTestOrder ? (
        <div className="rounded-[6px] border border-border bg-surface-subtle p-4 text-xs">
          <div className="mb-2 flex flex-wrap items-center justify-between gap-2">
            <span className="font-semibold text-ink">Latest isolated TEST order</span>
            <Badge tone="neutral">is_test = true</Badge>
          </div>
          <dl className="grid grid-cols-1 gap-2 sm:grid-cols-4">
            <div>
              <dt className="text-ink-muted">Order #</dt>
              <dd className="break-all font-mono text-ink">{lastTestOrder.orderNumber}</dd>
            </div>
            <div>
              <dt className="text-ink-muted">Provider TEST ref</dt>
              <dd className="break-all font-mono text-ink">
                {lastTestOrder.providerOrderId ?? "—"}
              </dd>
            </div>
            <div>
              <dt className="text-ink-muted">Grand total</dt>
              <dd className="cos-tabular font-medium text-ink">
                {formatMinorInr(lastTestOrder.grandTotalPaise ?? 0)}
              </dd>
            </div>
            <div>
              <dt className="text-ink-muted">Created</dt>
              <dd className="text-ink">{formatIstTimestamp(lastTestOrder.createdAt)}</dd>
            </div>
          </dl>
        </div>
      ) : null}
    </div>
  );
}
