import { useEffect, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Globe, Lock, RefreshCw, ShieldCheck, Unlink } from "lucide-react";
import type { RegisteredCustomDomainResponse, TenantDomainResponse } from "@commerceos/api-client";
import {
  Alert,
  Badge,
  Button,
  Dialog,
  EmptyState,
  ErrorState,
  Field,
  Input,
  Skeleton,
} from "@commerceos/ui";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { PageHeader, SurfaceCard } from "../../../components/layout/PagePrimitives";
import { getMerchantErrorMessage, isMerchantApiError } from "../../../lib/api/errors";
import { merchantQueryKeys } from "../../../lib/query/query-keys";
import { formatIstTimestamp } from "../../staff/validation/staff-validation";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import {
  disconnectCustomDomain,
  listTenantDomains,
  rotateDomainChallenge,
  verifyDomainDns,
} from "../api/domains-api";
import { AddCustomDomainForm } from "../components/AddCustomDomainForm";
import { DnsChallengePanel } from "../components/DnsChallengePanel";
import { SubdomainRecoveryCard } from "../components/SubdomainRecoveryCard";
import { useDomainStepUp } from "../hooks/useDomainStepUp";
import { deriveDomainStage, formatVerificationErrorCode } from "../validation/domain-validation";

export function DomainsPage() {
  const { activeTenantId } = useMerchantWorkspace();
  const tenantId = activeTenantId ?? "";
  return <DomainsWorkspaceView key={tenantId || "no-tenant"} tenantId={tenantId} />;
}

function DomainsWorkspaceView({ tenantId }: { readonly tenantId: string }) {
  const { apiClient } = useMerchantRuntime();
  const queryClient = useQueryClient();
  const { captureRequestScope, isScopeCurrent, beginPendingMutation } = useMerchantWorkspace();
  const runWithDomainStepUp = useDomainStepUp();

  const [activeChallenge, setActiveChallenge] = useState<RegisteredCustomDomainResponse | null>(
    null,
  );
  const [busyDomainId, setBusyDomainId] = useState<string | null>(null);
  const [busyAction, setBusyAction] = useState<"verify" | "rotate" | "disconnect" | null>(null);
  const [feedback, setFeedback] = useState<{
    readonly tone: "success" | "danger" | "info" | "warning";
    readonly title: string;
    readonly message: string;
  } | null>(null);
  const [disconnectTarget, setDisconnectTarget] = useState<TenantDomainResponse | null>(null);
  const [disconnectReason, setDisconnectReason] = useState("");
  const [cooldownSeconds, setCooldownSeconds] = useState(0);

  useEffect(() => {
    if (cooldownSeconds <= 0) return;
    const timer = setInterval(() => {
      setCooldownSeconds((prev) => (prev <= 1 ? 0 : prev - 1));
    }, 1000);
    return () => clearInterval(timer);
  }, [cooldownSeconds]);

  const domainsQuery = useQuery({
    queryKey: merchantQueryKeys.tenant(tenantId).domains(),
    queryFn: ({ signal }) => listTenantDomains(apiClient, signal),
    enabled: Boolean(tenantId),
    staleTime: 0,
    refetchOnMount: "always",
  });

  const data = domainsQuery.data;
  const domains = data?.domains ?? [];
  const permanentSubdomainRow = domains.find((d) => d.domainType === "SUBDOMAIN") ?? null;
  const customDomains = domains.filter((d) => d.domainType === "CUSTOM");
  const permanentHost = data?.permanentSubdomain ?? permanentSubdomainRow?.normalizedHost ?? null;
  const customDomainGate = data?.customDomainEntitlementStatus;
  const entitlementBlocked = Boolean(customDomainGate && customDomainGate !== "AVAILABLE");

  async function refreshDomains() {
    await queryClient.invalidateQueries({
      queryKey: merchantQueryKeys.tenant(tenantId).domains(),
    });
  }

  function handleRegistered(created: RegisteredCustomDomainResponse) {
    setActiveChallenge(created);
    setFeedback({
      tone: "success",
      title: "Custom domain registered",
      message: `Add the one-time DNS TXT record for ${created.domain?.normalizedHost ?? ""} and run verification.`,
    });
    void refreshDomains();
  }

  async function handleVerify(domain: TenantDomainResponse) {
    if (!domain.id || busyDomainId || cooldownSeconds > 0) return;
    const scope = captureRequestScope();
    const releaseMutation = beginPendingMutation(tenantId);
    setBusyDomainId(domain.id);
    setBusyAction("verify");
    setFeedback(null);

    try {
      const result = await runWithDomainStepUp(
        `Confirm your identity to verify DNS TXT ownership for ${domain.normalizedHost ?? "this domain"}.`,
        () => isScopeCurrent(scope),
        () => verifyDomainDns(apiClient, domain.id ?? "", domain.version ?? 1),
      );
      if (!isScopeCurrent(scope)) return;
      if (!result.ok) {
        if (result.cancelled) {
          setFeedback({
            tone: "info",
            title: "Verification cancelled",
            message: "Step-up verification was cancelled.",
          });
        } else {
          if (isMerchantApiError(result.error) && result.error.retryAfterSeconds) {
            setCooldownSeconds(result.error.retryAfterSeconds);
          }
          setFeedback({
            tone: "danger",
            title:
              isMerchantApiError(result.error) && result.error.kind === "RATE_LIMITED"
                ? "Verification rate limit reached"
                : "DNS verification did not succeed",
            message: getMerchantErrorMessage(result.error),
          });
        }
        void refreshDomains();
        return;
      }
      if (activeChallenge?.domain?.id === domain.id) {
        setActiveChallenge(null);
      }
      setFeedback({
        tone: "success",
        title: result.value.alreadyVerified
          ? "Ownership already verified"
          : "Domain ownership verified",
        message: result.value.routingEnabled
          ? `${domain.normalizedHost ?? "Domain"} is verified and active for public routing.`
          : `${domain.normalizedHost ?? "Domain"} ownership is verified. Public routing remains disabled until edge TLS becomes ACTIVE.`,
      });
      void refreshDomains();
    } finally {
      releaseMutation();
      if (isScopeCurrent(scope)) {
        setBusyDomainId(null);
        setBusyAction(null);
      }
    }
  }

  async function handleRotate(domain: TenantDomainResponse) {
    if (!domain.id || busyDomainId || cooldownSeconds > 0) return;
    const scope = captureRequestScope();
    const releaseMutation = beginPendingMutation(tenantId);
    setBusyDomainId(domain.id);
    setBusyAction("rotate");
    setFeedback(null);

    try {
      const result = await runWithDomainStepUp(
        `Confirm your identity to rotate the DNS TXT token for ${domain.normalizedHost ?? "this domain"}.`,
        () => isScopeCurrent(scope),
        () => rotateDomainChallenge(apiClient, domain.id ?? "", domain.version ?? 1),
      );
      if (!isScopeCurrent(scope)) return;
      if (!result.ok) {
        if (result.cancelled) {
          setFeedback({
            tone: "info",
            title: "Rotation cancelled",
            message: "Step-up verification was cancelled. Your previous token remains active.",
          });
        } else {
          if (isMerchantApiError(result.error) && result.error.retryAfterSeconds) {
            setCooldownSeconds(result.error.retryAfterSeconds);
          }
          setFeedback({
            tone: "danger",
            title: "Could not rotate DNS token",
            message: getMerchantErrorMessage(result.error),
          });
        }
        void refreshDomains();
        return;
      }
      setActiveChallenge(result.value);
      setFeedback({
        tone: "info",
        title: "Verification token rotated",
        message: `Generation #${result.value.challengeGeneration ?? ""} issued for ${domain.normalizedHost ?? ""}. Update your DNS TXT record before verifying.`,
      });
      void refreshDomains();
    } finally {
      releaseMutation();
      if (isScopeCurrent(scope)) {
        setBusyDomainId(null);
        setBusyAction(null);
      }
    }
  }

  async function handleConfirmDisconnect() {
    const target = disconnectTarget;
    if (!target?.id || busyDomainId) return;
    setDisconnectTarget(null);
    const scope = captureRequestScope();
    const releaseMutation = beginPendingMutation(tenantId);
    setBusyDomainId(target.id);
    setBusyAction("disconnect");
    setFeedback(null);

    const trimmedReason = disconnectReason.trim();
    try {
      const result = await runWithDomainStepUp(
        `Confirm your identity to disconnect ${target.normalizedHost ?? "this custom domain"}.`,
        () => isScopeCurrent(scope),
        () =>
          disconnectCustomDomain(
            apiClient,
            target.id ?? "",
            target.version ?? 1,
            trimmedReason ? { reason: trimmedReason } : {},
          ),
      );
      if (!isScopeCurrent(scope)) return;
      if (!result.ok) {
        if (result.cancelled) {
          setFeedback({
            tone: "info",
            title: "Disconnect cancelled",
            message: "Step-up verification was cancelled. The domain remains unchanged.",
          });
        } else {
          setFeedback({
            tone: "danger",
            title: "Could not disconnect domain",
            message: getMerchantErrorMessage(result.error),
          });
        }
        void refreshDomains();
        return;
      }
      setDisconnectReason("");
      if (activeChallenge?.domain?.id === target.id) {
        setActiveChallenge(null);
      }
      setFeedback({
        tone: "success",
        title: result.value.alreadyDisconnected
          ? "Domain already disconnected"
          : "Custom domain disconnected",
        message: result.value.restoredPrimarySubdomain
          ? `Routing stopped immediately. Primary storefront host restored to ${result.value.restoredPrimarySubdomain}. Previously issued CA certificates are not auto-revoked.`
          : "Routing stopped immediately and future certificate renewals are blocked. Previously issued CA certificates are not auto-revoked.",
      });
      void refreshDomains();
    } finally {
      releaseMutation();
      if (isScopeCurrent(scope)) {
        setBusyDomainId(null);
        setBusyAction(null);
      }
    }
  }

  return (
    <div className="space-y-6">
      <PageHeader
        title="Domains"
        description="Manage your permanent platform subdomain, register and verify custom storefronts via DNS TXT proof, and review TLS routing status."
        breadcrumbs={[
          { label: "Overview", to: "/" },
          { label: "Settings", to: "/settings" },
          { label: "Domains" },
        ]}
        actions={
          <Button
            variant="outline"
            size="sm"
            onClick={() => void domainsQuery.refetch()}
            disabled={domainsQuery.isFetching}
          >
            <RefreshCw className="h-3.5 w-3.5" aria-hidden="true" />
            Refresh
          </Button>
        }
      />

      {cooldownSeconds > 0 ? (
        <Alert tone="warning" title="Rate limit cooldown active">
          DNS verification and token rotation are temporarily paused. Try again in{" "}
          <span className="cos-tabular font-semibold">{cooldownSeconds}s</span>.
        </Alert>
      ) : null}

      {feedback ? (
        <Alert tone={feedback.tone} title={feedback.title}>
          {feedback.message}
        </Alert>
      ) : null}

      {domainsQuery.isLoading ? (
        <SurfaceCard title="Loading workspace domains">
          <div className="space-y-3">
            <Skeleton className="h-6 w-56" />
            <Skeleton className="h-16 w-full" />
            <Skeleton className="h-16 w-full" />
          </div>
        </SurfaceCard>
      ) : domainsQuery.isError ? (
        <SurfaceCard title="Domains unavailable">
          <ErrorState
            title="Could not load workspace domains"
            description={getMerchantErrorMessage(domainsQuery.error)}
            action={
              <Button variant="outline" size="sm" onClick={() => void domainsQuery.refetch()}>
                Retry
              </Button>
            }
          />
        </SurfaceCard>
      ) : (
        <>
          <SurfaceCard
            title="Permanent platform subdomain"
            description="Assigned at workspace creation and protected permanently under ADR-012."
            headerAction={
              <Badge tone="neutral">
                <Lock className="mr-1 h-3 w-3" aria-hidden="true" />
                Non-removable
              </Badge>
            }
          >
            {permanentSubdomainRow ? (
              <div className="flex flex-col gap-3 rounded-[6px] border border-border bg-surface-subtle p-4 sm:flex-row sm:items-center sm:justify-between">
                <div className="min-w-0 space-y-1">
                  <div className="flex flex-wrap items-center gap-2">
                    <Globe className="h-4 w-4 shrink-0 text-ink-muted" aria-hidden="true" />
                    <code className="break-all font-mono text-sm font-semibold text-ink">
                      {permanentSubdomainRow.normalizedHost}
                    </code>
                    {permanentSubdomainRow.primary ? <Badge tone="info">Primary</Badge> : null}
                    <Badge
                      tone={permanentSubdomainRow.tlsStatus === "ACTIVE" ? "success" : "warning"}
                    >
                      TLS: {permanentSubdomainRow.tlsStatus}
                    </Badge>
                    <Badge tone={permanentSubdomainRow.routingEnabled ? "success" : "neutral"}>
                      {permanentSubdomainRow.routingEnabled ? "Routing active" : "Routing inactive"}
                    </Badge>
                  </div>
                  <p className="text-xs text-ink-muted">
                    Ownership verified automatically. Remains available as a fallback when custom
                    domains are disconnected.
                  </p>
                </div>
              </div>
            ) : (
              <p className="text-sm text-ink-muted">
                {permanentHost
                  ? permanentHost
                  : "No permanent platform subdomain record was returned for this workspace."}
              </p>
            )}
          </SurfaceCard>

          <SurfaceCard
            title="Add custom domain"
            description="Requires workspace OWNER role, fresh authenticator MFA step-up, and active custom-domain entitlement."
          >
            <div className="space-y-4">
              <AddCustomDomainForm
                tenantId={tenantId}
                entitlementBlocked={entitlementBlocked}
                onRegistered={handleRegistered}
              />
              {activeChallenge ? (
                <DnsChallengePanel
                  challenge={activeChallenge}
                  onDismiss={() => setActiveChallenge(null)}
                />
              ) : null}
            </div>
          </SurfaceCard>

          <SurfaceCard
            title="Custom domains"
            description="Manual primary-domain switching is not exposed by the merchant REST API yet; disconnecting a primary custom domain automatically restores your permanent platform subdomain."
          >
            {customDomains.length === 0 ? (
              <EmptyState
                title="No custom domains registered"
                description="Your storefront remains reachable on its permanent platform subdomain. Custom domains can be registered on Growth and Pro plans while your subscription is active."
              />
            ) : (
              <ul className="space-y-3" aria-label="Registered custom domains">
                {customDomains.map((domain) => {
                  const stage = deriveDomainStage(domain);
                  const isBusy = busyDomainId === domain.id;
                  const canVerify = domain.status === "PENDING";
                  const canDisconnect = domain.removable && domain.status !== "DISCONNECTED";
                  return (
                    <li
                      key={domain.id}
                      className="space-y-3 rounded-[8px] border border-border bg-surface p-4"
                    >
                      <div className="flex flex-col gap-3 lg:flex-row lg:items-start lg:justify-between">
                        <div className="min-w-0 space-y-2">
                          <div className="flex flex-wrap items-center gap-2">
                            <code className="break-all font-mono text-sm font-semibold text-ink">
                              {domain.normalizedHost}
                            </code>
                            <Badge tone={stage.tone}>{stage.label}</Badge>
                            {domain.primary ? <Badge tone="info">Primary</Badge> : null}
                          </div>

                          <p className="text-xs text-ink-muted">{stage.description}</p>

                          <dl className="grid grid-cols-1 gap-x-6 gap-y-1.5 text-xs sm:grid-cols-2 lg:grid-cols-4">
                            <div>
                              <dt className="text-ink-muted">Ownership</dt>
                              <dd className="font-medium text-ink">{domain.status}</dd>
                            </div>
                            <div>
                              <dt className="text-ink-muted">Edge TLS</dt>
                              <dd className="font-medium text-ink">{domain.tlsStatus}</dd>
                            </div>
                            <div>
                              <dt className="text-ink-muted">Public routing</dt>
                              <dd className="font-medium text-ink">
                                {domain.routingEnabled ? "Enabled" : "Disabled"}
                              </dd>
                            </div>
                            <div>
                              <dt className="text-ink-muted">Record version</dt>
                              <dd className="cos-tabular font-mono text-ink">v{domain.version}</dd>
                            </div>
                          </dl>

                          {domain.dnsTxtRecordName && domain.status === "PENDING" ? (
                            <p className="break-all text-xs text-ink-muted">
                              TXT record:{" "}
                              <code className="font-mono text-ink">{domain.dnsTxtRecordName}</code>
                              {domain.challengeGeneration
                                ? ` · Generation #${domain.challengeGeneration}`
                                : ""}
                              {domain.challengeExpiresAt
                                ? ` · Expires ${formatIstTimestamp(domain.challengeExpiresAt)}`
                                : ""}
                            </p>
                          ) : null}

                          {domain.lastVerificationErrorCode && domain.status === "PENDING" ? (
                            <p className="text-xs text-warning">
                              {formatVerificationErrorCode(domain.lastVerificationErrorCode)}
                            </p>
                          ) : null}

                          {domain.status === "DISCONNECTED" && domain.disconnectedAt ? (
                            <p className="text-xs text-ink-muted">
                              Disconnected {formatIstTimestamp(domain.disconnectedAt)}
                              {domain.disconnectReason ? ` — ${domain.disconnectReason}` : ""}
                            </p>
                          ) : null}
                        </div>

                        <div className="flex flex-wrap items-center gap-2 lg:justify-end">
                          {canVerify ? (
                            <>
                              <Button
                                type="button"
                                variant="primary"
                                size="sm"
                                loading={isBusy && busyAction === "verify"}
                                disabled={Boolean(busyDomainId) || cooldownSeconds > 0}
                                onClick={() => void handleVerify(domain)}
                              >
                                <ShieldCheck className="h-3.5 w-3.5" aria-hidden="true" />
                                Verify DNS TXT
                              </Button>
                              <Button
                                type="button"
                                variant="outline"
                                size="sm"
                                loading={isBusy && busyAction === "rotate"}
                                disabled={Boolean(busyDomainId) || cooldownSeconds > 0}
                                onClick={() => void handleRotate(domain)}
                              >
                                <RefreshCw className="h-3.5 w-3.5" aria-hidden="true" />
                                Rotate token
                              </Button>
                            </>
                          ) : null}
                          {canDisconnect ? (
                            <Button
                              type="button"
                              variant="outline"
                              size="sm"
                              loading={isBusy && busyAction === "disconnect"}
                              disabled={Boolean(busyDomainId)}
                              onClick={() => {
                                setDisconnectReason("");
                                setDisconnectTarget(domain);
                              }}
                            >
                              <Unlink className="h-3.5 w-3.5" aria-hidden="true" />
                              Disconnect
                            </Button>
                          ) : null}
                        </div>
                      </div>
                    </li>
                  );
                })}
              </ul>
            )}
          </SurfaceCard>

          <SubdomainRecoveryCard permanentSubdomain={permanentHost} />
        </>
      )}

      <Dialog
        open={disconnectTarget !== null}
        onClose={() => {
          if (busyAction !== "disconnect") setDisconnectTarget(null);
        }}
        title="Disconnect custom domain?"
        description={
          disconnectTarget
            ? `Disconnecting ${disconnectTarget.normalizedHost ?? "this domain"} stops public routing immediately and blocks future TLS renewals. Your permanent subdomain, orders, and audit history remain intact. Previously issued CA certificates are not auto-revoked.`
            : ""
        }
        footer={
          <>
            <Button
              variant="outline"
              size="md"
              disabled={busyAction === "disconnect"}
              onClick={() => setDisconnectTarget(null)}
            >
              Cancel
            </Button>
            <Button
              variant="destructive"
              size="md"
              loading={busyAction === "disconnect"}
              onClick={() => void handleConfirmDisconnect()}
            >
              Disconnect domain
            </Button>
          </>
        }
      >
        <Field
          id="disconnect-domain-reason"
          label="Reason (optional)"
          description="Recorded in your tenant audit log (max 160 characters)."
        >
          <Input
            value={disconnectReason}
            onChange={(e) => setDisconnectReason(e.target.value)}
            maxLength={160}
            placeholder="e.g. Moving to a new storefront domain"
          />
        </Field>
      </Dialog>
    </div>
  );
}
