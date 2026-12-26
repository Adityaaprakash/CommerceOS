import { Link } from "react-router";
import type { ExchangeResponse, ReturnResponse } from "@commerceos/api-client";
import { Alert, Badge, Button, ErrorState } from "@commerceos/ui";
import { SurfaceCard } from "../../../components/layout/PagePrimitives";
import { getMerchantErrorMessage } from "../../../lib/api/errors";
import {
  formatRequestedResolution,
  formatReturnReasonLabel,
  formatReturnTimestamp,
  formatShortId,
  isRtoReturn,
} from "../returns-format";
import { ExchangeStatusBadge, ReturnStatusBadge } from "./ReturnStatusBadges";

export function OrderReturnsSummarySection({
  returns,
  exchanges = [],
  replacementOriginExchange = null,
  isLoading,
  isError,
  error,
  onRetry,
}: {
  readonly returns: readonly ReturnResponse[];
  readonly exchanges?: readonly ExchangeResponse[];
  readonly replacementOriginExchange?: ExchangeResponse | null;
  readonly isLoading: boolean;
  readonly isError: boolean;
  readonly error: unknown;
  readonly onRetry: () => void;
}) {
  const exchangesByReturnId = new Map<string, ExchangeResponse[]>();
  for (const ex of exchanges) {
    if (!ex.returnRequestId) continue;
    const list = exchangesByReturnId.get(ex.returnRequestId) ?? [];
    list.push(ex);
    exchangesByReturnId.set(ex.returnRequestId, list);
  }

  return (
    <SurfaceCard
      title="Returns & exchanges on this order"
      description="Customer return requests, RTO-originated returns, and equal-price replacement links."
      headerAction={
        <Button asChild variant="outline" size="sm">
          <Link to="/returns">All returns</Link>
        </Button>
      }
    >
      {replacementOriginExchange ? (
        <div className="mb-4">
          <Alert tone="info" title="Zero-total replacement exchange order">
            Created from return{" "}
            {replacementOriginExchange.returnRequestId ? (
              <Link
                to={`/returns/${replacementOriginExchange.returnRequestId}`}
                className="font-mono font-semibold underline"
              >
                {formatShortId(replacementOriginExchange.returnRequestId)}
              </Link>
            ) : (
              "—"
            )}{" "}
            {replacementOriginExchange.originalOrderId ? (
              <>
                for original order{" "}
                <Link
                  to={`/orders/${replacementOriginExchange.originalOrderId}`}
                  className="font-mono font-semibold underline"
                >
                  {formatShortId(replacementOriginExchange.originalOrderId)}
                </Link>
              </>
            ) : null}
            . Inventory was freshly allocated for standard pack and dispatch.
          </Alert>
        </div>
      ) : null}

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
          {returns.map((ret) => {
            const linkedExchanges = ret.id ? (exchangesByReturnId.get(ret.id) ?? []) : [];
            return (
              <li
                key={ret.id}
                className="space-y-2 rounded-[8px] border border-border bg-surface-subtle/40 px-4 py-3 text-sm"
              >
                <div className="flex flex-wrap items-center justify-between gap-2">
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
                </div>

                {linkedExchanges.length > 0 ? (
                  <div className="flex flex-wrap items-center gap-2 border-t border-border/70 pt-2 text-xs">
                    {linkedExchanges.map((ex) => (
                      <div key={ex.id} className="flex flex-wrap items-center gap-2">
                        <ExchangeStatusBadge status={ex.status} />
                        {ex.replacementOrderId ? (
                          <Link
                            to={`/orders/${ex.replacementOrderId}`}
                            className="font-mono font-medium text-ink underline-offset-4 hover:underline"
                          >
                            Replacement{" "}
                            {ex.replacementOrderDisplayNumber ??
                              formatShortId(ex.replacementOrderId)}
                          </Link>
                        ) : ex.refundFallbackPending ? (
                          <span className="text-ink-muted">
                            {ex.fallbackReason ?? "Refund fallback pending on order ledger."}
                          </span>
                        ) : null}
                      </div>
                    ))}
                  </div>
                ) : null}
              </li>
            );
          })}
        </ul>
      )}
    </SurfaceCard>
  );
}
