import { useRef, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { RefreshCw } from "lucide-react";
import type { BillingInvoiceView, PlanCatalogItemView } from "@commerceos/api-client";
import { Alert, Button, ErrorState, Skeleton } from "@commerceos/ui";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { PageHeader } from "../../../components/layout/PagePrimitives";
import { getMerchantErrorMessage, isMerchantApiError } from "../../../lib/api/errors";
import { merchantQueryKeys } from "../../../lib/query/query-keys";
import { triggerSecureAttachmentDownload } from "../../exports/exports-format";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import {
  getBillingInvoiceDownload,
  getMerchantSubscription,
  initiatePlanChange,
  listBillingInvoices,
} from "../api/billing-api";
import {
  buildSafeInvoiceFileName,
  createBillingIdempotencyKey,
  formatBillingTimestamp,
  getSafeBillingDownloadHref,
  isBlockingPendingOperation,
} from "../billing-format";
import { BillingInvoicesSection } from "../components/BillingInvoicesSection";
import { PaymentRecoveryBanner } from "../components/PaymentRecoveryBanner";
import { PlanSelectionSection } from "../components/PlanSelectionSection";
import { SubscriptionOverviewCard } from "../components/SubscriptionOverviewCard";
import { TermsHistorySection } from "../components/TermsHistorySection";
import { UsageQuotasSection } from "../components/UsageQuotasSection";
import { useBillingStepUp } from "../hooks/useBillingStepUp";
import { recoverMerchantSubscription } from "../api/billing-api";

function resolveAllowLoopbackHttp(isProduction: boolean): boolean {
  if (!isProduction) return true;
  if (typeof window === "undefined") return false;
  return window.location.hostname === "localhost" || window.location.hostname === "127.0.0.1";
}

interface PendingPlanAttempt {
  readonly signature: string;
  readonly idempotencyKey: string;
}

export function BillingPage() {
  const { activeTenantId } = useMerchantWorkspace();
  const tenantId = activeTenantId ?? "";
  return <BillingWorkspaceView key={tenantId || "no-tenant"} tenantId={tenantId} />;
}

function BillingWorkspaceView({ tenantId }: { readonly tenantId: string }) {
  const { apiClient, config } = useMerchantRuntime();
  const queryClient = useQueryClient();
  const { captureRequestScope, isScopeCurrent, beginPendingMutation } = useMerchantWorkspace();
  const runWithBillingStepUp = useBillingStepUp();

  const [selectedPlan, setSelectedPlan] = useState<PlanCatalogItemView | null>(null);
  const [confirmError, setConfirmError] = useState<string | null>(null);
  const [submittingChange, setSubmittingChange] = useState(false);
  const [recovering, setRecovering] = useState(false);
  const [downloadingInvoiceId, setDownloadingInvoiceId] = useState<string | null>(null);
  const [feedback, setFeedback] = useState<{
    readonly tone: "success" | "info" | "warning" | "danger";
    readonly title: string;
    readonly message: string;
  } | null>(null);

  const pendingAttemptRef = useRef<PendingPlanAttempt | null>(null);

  const subscriptionQuery = useQuery({
    queryKey: merchantQueryKeys.tenant(tenantId).subscription(),
    queryFn: ({ signal }) => getMerchantSubscription(apiClient, signal),
    enabled: Boolean(tenantId),
    staleTime: 0,
    refetchOnMount: "always",
  });

  const invoicesQuery = useQuery({
    queryKey: merchantQueryKeys.tenant(tenantId).billingInvoices(),
    queryFn: ({ signal }) => listBillingInvoices(apiClient, 20, signal),
    enabled: Boolean(tenantId),
    staleTime: 0,
    refetchOnMount: "always",
  });

  const subscription = subscriptionQuery.data;
  const hasBlockingOperation = isBlockingPendingOperation(subscription?.pendingOperation?.status);

  async function refreshBillingData() {
    await Promise.all([
      queryClient.invalidateQueries({
        queryKey: merchantQueryKeys.tenant(tenantId).subscription(),
      }),
      queryClient.invalidateQueries({
        queryKey: merchantQueryKeys.tenant(tenantId).billingInvoices(),
      }),
    ]);
  }

  function handleSelectPlan(plan: PlanCatalogItemView) {
    if (hasBlockingOperation || submittingChange) return;
    setConfirmError(null);
    setFeedback(null);
    setSelectedPlan(plan);
  }

  function handleCancelSelect() {
    if (submittingChange) return;
    setSelectedPlan(null);
    setConfirmError(null);
    pendingAttemptRef.current = null;
  }

  async function handleConfirmChange() {
    if (!selectedPlan?.code || submittingChange || hasBlockingOperation) return;
    const targetPlan = selectedPlan;
    const planCode = targetPlan.code!;
    const signature = `${tenantId}:${planCode}:${targetPlan.version ?? 1}`;
    if (!pendingAttemptRef.current || pendingAttemptRef.current.signature !== signature) {
      pendingAttemptRef.current = {
        signature,
        idempotencyKey: createBillingIdempotencyKey(tenantId, planCode, targetPlan.version),
      };
    }
    const idempotencyKey = pendingAttemptRef.current.idempotencyKey;

    const scope = captureRequestScope();
    const releaseMutation = beginPendingMutation(tenantId);
    setSubmittingChange(true);
    setConfirmError(null);
    setFeedback(null);

    try {
      const result = await runWithBillingStepUp(
        `Confirm your identity to initiate a subscription change to ${targetPlan.name ?? planCode}.`,
        () => isScopeCurrent(scope),
        () =>
          initiatePlanChange(
            apiClient,
            { planCode, planVersion: targetPlan.version },
            idempotencyKey,
          ),
      );
      if (!isScopeCurrent(scope)) return;
      if (!result.ok) {
        if (result.cancelled) {
          setConfirmError("Step-up verification was cancelled. No billing operation was started.");
        } else {
          setConfirmError(getMerchantErrorMessage(result.error));
          if (isMerchantApiError(result.error) && result.error.kind === "CONFLICT") {
            void refreshBillingData();
          }
        }
        return;
      }

      pendingAttemptRef.current = null;
      setSelectedPlan(null);
      const op = result.value;
      if (op.status === "OUTCOME_UNKNOWN" || op.status === "RECONCILIATION_REQUIRED") {
        setFeedback({
          tone: "danger",
          title: "Confirmation outcome unknown",
          message:
            "The provider request returned an uncertain outcome. Do not retry the plan change — use Check provider status to reconcile safely.",
        });
      } else {
        setFeedback({
          tone: "info",
          title: op.idempotentReplay ? "Existing request returned" : "Authorization required",
          message: `Plan change to ${op.targetPlanCode ?? targetPlan.code} is ${op.status ?? "pending"}. Your workspace plan updates only after verified provider confirmation.`,
        });
      }
      await refreshBillingData();
    } finally {
      releaseMutation();
      if (isScopeCurrent(scope)) {
        setSubmittingChange(false);
      }
    }
  }

  async function handleRecover() {
    if (recovering) return;
    const scope = captureRequestScope();
    const releaseMutation = beginPendingMutation(tenantId);
    setRecovering(true);
    setFeedback(null);

    try {
      const result = await runWithBillingStepUp(
        "Confirm your identity to run an authoritative subscription status check with the billing provider.",
        () => isScopeCurrent(scope),
        () => recoverMerchantSubscription(apiClient),
      );
      if (!isScopeCurrent(scope)) return;
      if (!result.ok) {
        if (result.cancelled) {
          setFeedback({
            tone: "info",
            title: "Status check cancelled",
            message: "Step-up verification was cancelled. Subscription state was not changed.",
          });
        } else {
          setFeedback({
            tone: "danger",
            title: "Could not verify provider status",
            message: getMerchantErrorMessage(result.error),
          });
        }
        return;
      }

      const rec = result.value;
      const tone =
        (rec.operationsEscalated ?? 0) > 0 || (rec.operationsUnavailable ?? 0) > 0
          ? "warning"
          : "success";
      setFeedback({
        tone,
        title: "Provider status checked",
        message: `Current state: ${rec.currentSubscriptionState ?? "UNKNOWN"}. Scanned ${rec.operationsScanned ?? 0}, reconciled ${rec.operationsReconciled ?? 0}, escalated ${rec.operationsEscalated ?? 0}, unavailable ${rec.operationsUnavailable ?? 0}.`,
      });
      await refreshBillingData();
    } finally {
      releaseMutation();
      if (isScopeCurrent(scope)) {
        setRecovering(false);
      }
    }
  }

  async function handleDownloadInvoice(invoice: BillingInvoiceView) {
    if (!invoice.id || downloadingInvoiceId) return;
    const scope = captureRequestScope();
    setDownloadingInvoiceId(invoice.id);
    setFeedback(null);

    try {
      const auth = await getBillingInvoiceDownload(apiClient, invoice.id);
      if (!isScopeCurrent(scope)) return;
      if (auth.expiresAt) {
        const expiryMs = Date.parse(auth.expiresAt);
        if (!Number.isNaN(expiryMs) && expiryMs <= Date.now()) {
          setFeedback({
            tone: "warning",
            title: "Download link expired",
            message: "The generated download URL had already expired. Please request a fresh link.",
          });
          return;
        }
      }
      const allowLoopback = resolveAllowLoopbackHttp(config.isProduction);
      const safeHref = getSafeBillingDownloadHref(auth.downloadUrl, allowLoopback);
      if (!safeHref) {
        setFeedback({
          tone: "danger",
          title: "Unsafe download link rejected",
          message: "The server returned an invalid invoice download link. No navigation occurred.",
        });
        return;
      }
      triggerSecureAttachmentDownload(
        safeHref,
        buildSafeInvoiceFileName(auth.invoiceNumber ?? invoice.invoiceNumber, invoice.id),
      );
      setFeedback({
        tone: "success",
        title: "Invoice download started",
        message: `Started private download for ${auth.invoiceNumber ?? invoice.invoiceNumber ?? "invoice"}${
          auth.expiresAt ? `. Link expires ${formatBillingTimestamp(auth.expiresAt)}.` : "."
        }${auth.gstProvisional ? " Marked provisional pending CA GST review (R-05)." : ""}`,
      });
    } catch (error) {
      if (!isScopeCurrent(scope)) return;
      setFeedback({
        tone: "danger",
        title: "Could not download invoice",
        message: getMerchantErrorMessage(error),
      });
    } finally {
      if (isScopeCurrent(scope)) {
        setDownloadingInvoiceId(null);
      }
    }
  }

  const invoices = invoicesQuery.data ?? subscription?.invoices ?? [];
  const invoicesError = invoicesQuery.isError ? getMerchantErrorMessage(invoicesQuery.error) : null;

  return (
    <div className="space-y-6">
      <PageHeader
        breadcrumbs={[{ label: "Overview", to: "/" }, { label: "Billing" }]}
        title="Subscription & billing"
        description="Owner-only SaaS plan management, mandate status, payment recovery, and immutable billing invoices."
        actions={
          <Button
            variant="secondary"
            size="sm"
            loading={subscriptionQuery.isFetching || invoicesQuery.isFetching}
            onClick={() => void refreshBillingData()}
          >
            <RefreshCw className="h-3.5 w-3.5" aria-hidden="true" />
            Refresh
          </Button>
        }
      />

      {feedback ? (
        <Alert tone={feedback.tone} title={feedback.title}>
          {feedback.message}
        </Alert>
      ) : null}

      {subscriptionQuery.isLoading ? (
        <div className="space-y-4" aria-label="Loading subscription details">
          <Skeleton className="h-44 w-full" />
          <Skeleton className="h-64 w-full" />
        </div>
      ) : subscriptionQuery.isError ? (
        <ErrorState
          title="Could not load subscription details"
          description={getMerchantErrorMessage(subscriptionQuery.error)}
          action={
            <Button variant="secondary" size="sm" onClick={() => void subscriptionQuery.refetch()}>
              Retry
            </Button>
          }
        />
      ) : subscription ? (
        <>
          <PaymentRecoveryBanner
            subscription={subscription}
            recovering={recovering}
            onRecover={() => void handleRecover()}
          />

          <SubscriptionOverviewCard subscription={subscription} />

          <UsageQuotasSection
            quotas={subscription.usageQuotas ?? []}
            planName={subscription.summary?.planName ?? subscription.summary?.planCode}
          />

          <PlanSelectionSection
            plans={subscription.availablePlans ?? []}
            currentPlanCode={subscription.summary?.planCode}
            currentPlanVersion={subscription.planVersion}
            currentState={subscription.summary?.state}
            hasBlockingOperation={hasBlockingOperation}
            selectedPlan={selectedPlan}
            submitting={submittingChange}
            confirmError={confirmError}
            onSelectPlan={handleSelectPlan}
            onCancelSelect={handleCancelSelect}
            onConfirmChange={() => void handleConfirmChange()}
          />

          <BillingInvoicesSection
            invoices={invoices}
            loading={invoicesQuery.isLoading && !subscription.invoices}
            errorMessage={invoicesError}
            downloadingInvoiceId={downloadingInvoiceId}
            onRetry={() => void invoicesQuery.refetch()}
            onDownload={(inv) => void handleDownloadInvoice(inv)}
          />

          <TermsHistorySection history={subscription.termsHistory ?? []} />
        </>
      ) : null}
    </div>
  );
}
