import { Link } from "react-router";
import type { ReturnResponse } from "@commerceos/api-client";
import { Badge, Button, ErrorState } from "@commerceos/ui";
import { SurfaceCard } from "../../../components/layout/PagePrimitives";
import { getMerchantErrorMessage } from "../../../lib/api/errors";
import {
  formatRequestedResolution,
  formatReturnReasonLabel,
  formatReturnTimestamp,
  formatShortId,
  isRtoReturn,
} from "../returns-format";
import { ReturnStatusBadge } from "./ReturnStatusBadges";

export function OrderReturnsSummarySection({
  returns,
  isLoading,
  isError,
  error,
  onRetry,
}: {
  readonly returns: readonly ReturnResponse[];
  readonly isLoading: boolean;
  readonly isError: boolean;
  readonly error: unknown;
  readonly onRetry: () => void;
}) {
  return (
    <SurfaceCard
      title="Returns on this order"
      description="Customer return requests and RTO-originated returns linked to this order."
      headerAction={
        <Button asChild variant="outline" size="sm">
          <Link to="/returns">All returns</Link>
        </Button>
      }
    >
      {isError ? (
        <ErrorState
          title="Could not load linked returns"
          description={getMerchantErrorMessage(error)}
          action={
            <Button variant="outline" size="sm" onClick={onRetry}>
              Retry
            </Button>
          }
        />
      ) : isLoading ? (
        <p className="text-sm text-ink-muted">Loading linked returns…</p>
      ) : returns.length === 0 ? (
        <p className="text-sm text-ink-muted">No return requests associated with this order.</p>
      ) : (
        <ul className="space-y-2.5">
          {returns.map((ret) => (
            <li
              key={ret.id}
              className="flex flex-wrap items-center justify-between gap-2 rounded-[8px] border border-border bg-surface-subtle/40 px-4 py-3 text-sm"
            >
              <div className="space-y-1">
                <div className="flex flex-wrap items-center gap-2">
                  {ret.id ? (
                    <Link
                      to={`/returns/${ret.id}`}
                      className="font-mono text-xs font-semibold text-ink underline-offset-4 hover:underline"
                    >
                      {formatShortId(ret.id)}
                    </Link>
                  ) : null}
                  <ReturnStatusBadge status={ret.status} />
                  {isRtoReturn(ret) ? <Badge tone="info">RTO</Badge> : null}
                </div>
                <p className="text-xs text-ink-muted">
                  {formatReturnReasonLabel(ret.reason)} ·{" "}
                  {formatRequestedResolution(ret.requestedResolution)} · Updated{" "}
                  {formatReturnTimestamp(ret.updatedAt ?? ret.createdAt)}
                </p>
              </div>
              {ret.id ? (
                <Button asChild variant="outline" size="sm">
                  <Link to={`/returns/${ret.id}`}>Open return</Link>
                </Button>
              ) : null}
            </li>
          ))}
        </ul>
      )}
    </SurfaceCard>
  );
}
