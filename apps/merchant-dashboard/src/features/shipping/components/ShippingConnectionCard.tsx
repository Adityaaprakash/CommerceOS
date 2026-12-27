import { KeyRound, PowerOff, RefreshCw, ShieldCheck } from "lucide-react";
import type { ShippingConnectionView, ShippingMode } from "@commerceos/api-client";
import { Alert, Badge, Button } from "@commerceos/ui";
import { SurfaceCard } from "../../../components/layout/PagePrimitives";
import {
  formatShippingConnStatusLabel,
  formatShippingModeLabel,
  formatShippingTimestampIst,
  formatShippingValidationLabel,
} from "../validation/shipping-validation";

export interface ShippingConnectionCardProps {
  readonly mode: ShippingMode;
  readonly connection: ShippingConnectionView | null;
  readonly testing: boolean;
  readonly disabling: boolean;
  readonly busyOther: boolean;
  readonly onConfigureOrRotate: (
    mode: ShippingMode,
    existing: ShippingConnectionView | null,
  ) => void;
  readonly onTest: (mode: ShippingMode) => void;
  readonly onDisable: (connection: ShippingConnectionView) => void;
}

export function ShippingConnectionCard({
  mode,
  connection,
  testing,
  disabling,
  busyOther,
  onConfigureOrRotate,
  onTest,
  onDisable,
}: ShippingConnectionCardProps) {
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
      title={`Shiprocket ${formatShippingModeLabel(mode)}`}
      description={
        isLive
          ? "Production courier credentials used for real order bookings, pickups, and tracking."
          : "Sandbox courier credentials used to validate pickup location and webhook connectivity."
      }
      headerAction={
        <div className="flex flex-wrap items-center gap-2">
          <Badge tone={isLive ? "warning" : "info"}>{isLive ? "MODE: LIVE" : "MODE: TEST"}</Badge>
          <Badge tone={isActive ? "success" : "neutral"}>
            {formatShippingConnStatusLabel(connection?.status)}
          </Badge>
          {connection ? (
            <Badge tone={validationTone}>
              {formatShippingValidationLabel(connection.validationStatus)}
            </Badge>
          ) : null}
        </div>
      }
    >
      <div className="space-y-4">
        {isLive ? (
          <Alert tone="warning" title="Production courier boundary">
            LIVE Shiprocket credentials affect real courier shipments, AWBs, and pickups. Confirm
            commercial terms and pickup configuration before enabling live bookings.
          </Alert>
        ) : null}

        {!connection ? (
          <div className="rounded-[6px] border border-dashed border-border bg-surface-subtle p-5 text-sm text-ink-muted">
            No active Shiprocket {mode} connection is configured. API passwords and webhook secrets
            are envelope-encrypted server-side and never re-exposed.
          </div>
        ) : (
          <>
            {isActive && connection.validationStatus === "UNVERIFIED" ? (
              <Alert tone="info" title="Validation recommended">
                Credentials are saved as unverified. Run <strong>Test connection</strong> to verify
                courier access (requires step-up MFA).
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
                  External account &amp; pickup
                </dt>
                <dd className="mt-1 break-words text-xs font-medium text-ink">
                  <span className="font-mono">{connection.externalAccountId ?? "—"}</span> ·{" "}
                  {connection.pickupLocationName ?? "—"}
                </dd>
              </div>
              <div>
                <dt className="text-xs font-medium uppercase tracking-[0.04em] text-ink-muted">
                  API email (masked)
                </dt>
                <dd className="mt-1 break-all font-mono text-xs font-medium text-ink">
                  {connection.emailMasked ?? "—"}
                </dd>
              </div>
              <div>
                <dt className="text-xs font-medium uppercase tracking-[0.04em] text-ink-muted">
                  Password &amp; webhook
                </dt>
                <dd className="mt-1 text-xs font-medium text-ink">
                  Password stored (never re-exposed) · Webhook:{" "}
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
                  {formatShippingTimestampIst(connection.lastValidatedAt)}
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
