import type { ShippingConnectionView } from "@commerceos/api-client";
import { Badge } from "@commerceos/ui";

function validationTone(
  status: ShippingConnectionView["validationStatus"],
): "success" | "warning" | "danger" | "neutral" {
  if (status === "VERIFIED") return "success";
  if (status === "INVALID") return "danger";
  if (status === "UNVERIFIED") return "warning";
  return "neutral";
}

/**
 * Displays ONLY masked, non-secret shipping connection availability metadata for OWNER roles
 * holding INTEGRATIONS_MANAGE. Never renders encryption metadata, credential versions, or secrets.
 */
export function ShippingConnectionBanner({
  canManageIntegrations,
  connections,
  isLoading,
  isError,
}: {
  readonly canManageIntegrations: boolean;
  readonly connections: readonly ShippingConnectionView[];
  readonly isLoading: boolean;
  readonly isError: boolean;
}) {
  if (!canManageIntegrations) {
    return (
      <p className="mb-3 text-xs text-ink-muted">
        Manual fulfilment works without a courier integration. Shiprocket availability is verified
        by the backend; credential configuration is managed by workspace owners (Phase 9G).
      </p>
    );
  }

  if (isLoading) {
    return <p className="mb-3 text-xs text-ink-muted">Checking workspace courier connections…</p>;
  }

  if (isError) {
    return (
      <p className="mb-3 text-xs text-ink-muted">
        Courier connection status is temporarily unavailable. Manual fulfilment remains available.
      </p>
    );
  }

  if (connections.length === 0) {
    return (
      <div className="mb-3 flex flex-wrap items-center gap-2 text-xs text-ink-muted">
        <Badge tone="neutral">Shiprocket: Not configured</Badge>
        <span>Use manual fulfilment or configure credentials in Shipping settings (Phase 9G).</span>
      </div>
    );
  }

  return (
    <div className="mb-3 flex flex-wrap items-center gap-2 text-xs">
      {connections.map((conn) => (
        <div
          key={conn.id ?? `${conn.provider}-${conn.mode}`}
          className="inline-flex flex-wrap items-center gap-1.5 rounded-[6px] border border-border bg-surface-subtle/60 px-2.5 py-1"
        >
          <span className="font-medium text-ink">{conn.provider ?? "Courier"}</span>
          {conn.mode ? <Badge tone="neutral">{conn.mode}</Badge> : null}
          <Badge tone={conn.status === "ACTIVE" ? "info" : "neutral"}>
            {conn.status === "ACTIVE" ? "Connected" : "Disabled"}
          </Badge>
          {conn.validationStatus ? (
            <Badge tone={validationTone(conn.validationStatus)}>{conn.validationStatus}</Badge>
          ) : null}
          {conn.pickupLocationName ? (
            <span className="text-ink-muted">Pickup: {conn.pickupLocationName}</span>
          ) : null}
        </div>
      ))}
    </div>
  );
}
