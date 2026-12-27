import { KeyRound, PowerOff, RefreshCw, ShieldCheck } from "lucide-react";
import type { PaymentConnectionView, PaymentMode } from "@commerceos/api-client";
import { Alert, Badge, Button } from "@commerceos/ui";
import { SurfaceCard } from "../../../components/layout/PagePrimitives";
import {
  formatConnectionStatusLabel,
  formatPaymentModeLabel,
  formatPaymentTimestampIst,
  formatValidationStatusLabel,
} from "../validation/payments-validation";

export interface PaymentConnectionCardProps {
  readonly mode: PaymentMode;
  readonly connection: PaymentConnectionView | null;
  readonly testing: boolean;
  readonly disabling: boolean;
  readonly busyOther: boolean;
  readonly onConfigureOrRotate: (mode: PaymentMode, existing: PaymentConnectionView | null) => void;
  readonly onTest: (mode: PaymentMode) => void;
  readonly onDisable: (connection: PaymentConnectionView) => void;
}

export function PaymentConnectionCard({
  mode,
  connection,
  testing,
  disabling,
  busyOther,
  onConfigureOrRotate,
  onTest,
  onDisable,
}: PaymentConnectionCardProps) {
  const isLive = mode === "LIVE";
  const isActive = connection?.status === "ACTIVE";
  const validationTone =
    connection?.validationStatus === "VERIFIED"
      ? "success"
      : connection?.validationStatus === "INVALID"
        ? "danger"
        : "warning";

  return (
    <SurfaceCard
      title={
        <span className="flex flex-wrap items-center gap-2">
          <span>Razorpay {formatPaymentModeLabel(mode)}</span>
        </span>
      }
      description={
        isLive
          ? "Production gateway credentials used for live customer prepaid checkouts and captures."
          : "Sandbox gateway credentials used to test checkout, verification, and webhooks safely."
      }
      headerAction={
        <div className="flex flex-wrap items-center gap-2">
          <Badge tone={isLive ? "warning" : "info"}>{isLive ? "MODE: LIVE" : "MODE: TEST"}</Badge>
          <Badge tone={isActive ? "success" : "neutral"}>
            {formatConnectionStatusLabel(connection?.status)}
          </Badge>
          {connection ? (
            <Badge tone={validationTone}>
              {formatValidationStatusLabel(connection.validationStatus)}
            </Badge>
          ) : null}
        </div>
      }
    >
      <div className="space-y-4">
        {isLive ? (
          <Alert tone="warning" title="Production mode boundary">
            LIVE credentials process real customer money. Complete Razorpay KYC/onboarding and
            verify sandbox checkout before enabling live traffic.
          </Alert>
        ) : null}

        {!connection ? (
          <div className="rounded-[6px] border border-dashed border-border bg-surface-subtle p-5 text-sm text-ink-muted">
            No active Razorpay {mode} connection is configured for this workspace. Secrets are
            envelope-encrypted on the server and are never shown again after submission.
          </div>
        ) : (
          <>
            {isActive && connection.validationStatus === "UNVERIFIED" ? (
              <Alert tone="info" title="Validation recommended">
                Credentials have been saved as unverified. Run <strong>Test connection</strong> to
                validate with the payment gateway (requires step-up MFA).
              </Alert>
            ) : null}

            {connection.validationStatus === "INVALID" && connection.lastValidationError ? (
              <Alert tone="danger" title="Last validation failed">
                {connection.lastValidationError}
              </Alert>
            ) : null}

            <dl className="grid grid-cols-1 gap-3 rounded-[6px] border border-border bg-surface-subtle p-4 text-sm sm:grid-cols-2 lg:grid-cols-3">
              <div>
                <dt className="text-xs font-medium uppercase tracking-[0.04em] text-ink-muted">
                  Connection reference
                </dt>
                <dd className="mt-1 break-all font-mono text-xs font-medium text-ink">
                  {connection.connectionRef ?? "—"}
                </dd>
              </div>
              <div>
                <dt className="text-xs font-medium uppercase tracking-[0.04em] text-ink-muted">
                  External account ID
                </dt>
                <dd className="mt-1 break-all font-mono text-xs font-medium text-ink">
                  {connection.externalAccountId ?? "—"}
                </dd>
              </div>
              <div>
                <dt className="text-xs font-medium uppercase tracking-[0.04em] text-ink-muted">
                  Key ID (masked)
                </dt>
                <dd className="mt-1 font-mono text-xs font-medium text-ink">
                  {connection.keyIdMasked ?? "—"}
                </dd>
              </div>
              <div>
                <dt className="text-xs font-medium uppercase tracking-[0.04em] text-ink-muted">
                  Key Secret &amp; Webhook
                </dt>
                <dd className="mt-1 text-xs font-medium text-ink">
                  Secret stored (never re-exposed) · Webhook:{" "}
                  {connection.webhookSecretConfigured ? "Configured" : "Not configured"}
                </dd>
              </div>
              <div>
                <dt className="text-xs font-medium uppercase tracking-[0.04em] text-ink-muted">
                  Versions &amp; key ID
                </dt>
                <dd className="cos-tabular mt-1 text-xs font-medium text-ink">
                  Record v{connection.version ?? 1} · Creds v{connection.credentialVersion ?? 1} ·{" "}
                  <span className="font-mono">{connection.encryptionKeyId ?? "—"}</span>
                </dd>
              </div>
              <div>
                <dt className="text-xs font-medium uppercase tracking-[0.04em] text-ink-muted">
                  Last validated
                </dt>
                <dd className="mt-1 text-xs font-medium text-ink">
                  {formatPaymentTimestampIst(connection.lastValidatedAt)}
                </dd>
              </div>
            </dl>
          </>
        )}

        <div className="flex flex-wrap items-center justify-end gap-2 border-t border-border pt-4">
          <Button
            variant="primary"
            size="sm"
            disabled={testing || disabling || busyOther}
            onClick={() => onConfigureOrRotate(mode, isActive ? connection : null)}
          >
            {isActive ? (
              <>
                <RefreshCw className="h-3.5 w-3.5" aria-hidden="true" />
                Rotate credentials
              </>
            ) : (
              <>
                <KeyRound className="h-3.5 w-3.5" aria-hidden="true" />
                Configure {mode}
              </>
            )}
          </Button>
          {isActive ? (
            <>
              <Button
                variant="outline"
                size="sm"
                loading={testing}
                disabled={disabling || busyOther}
                onClick={() => onTest(mode)}
              >
                <ShieldCheck className="h-3.5 w-3.5" aria-hidden="true" />
                Test connection
              </Button>
              <Button
                variant="outline"
                size="sm"
                loading={disabling}
                disabled={testing || busyOther}
                onClick={() => onDisable(connection)}
              >
                <PowerOff className="h-3.5 w-3.5" aria-hidden="true" />
                Disable
              </Button>
            </>
          ) : null}
        </div>
      </div>
    </SurfaceCard>
  );
}
