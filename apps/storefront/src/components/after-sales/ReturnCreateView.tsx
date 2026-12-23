"use client";

import * as React from "react";
import Link from "next/link";
import { useRouter } from "next/navigation";
import type { ShopperOrderDetailResponse } from "@commerceos/api-client";
import { Alert, Button, Checkbox, Field, Heading, Input, Select, Text } from "@commerceos/ui";
import {
  createBrowserAfterSalesClient,
  type BrowserAfterSalesClient,
} from "../../lib/after-sales/after-sales-client";
import {
  RETURN_REASON_OPTIONS,
  RETURN_RESOLUTION_OPTIONS,
} from "../../lib/after-sales/after-sales-format";
import { StorefrontApiError } from "../../lib/api/errors";
import { requireCsrfToken } from "../../lib/auth/auth-validation";
import { formatShopperVariantLabel } from "../../lib/cart/cart-media";

export interface ReturnCreateViewProps {
  readonly order: ShopperOrderDetailResponse;
  readonly clientFactory?: () => BrowserAfterSalesClient;
}

type ReasonValue = (typeof RETURN_REASON_OPTIONS)[number]["value"];
type ResolutionValue = (typeof RETURN_RESOLUTION_OPTIONS)[number]["value"];

function makeReturnKey(): string {
  const rand =
    typeof crypto !== "undefined" && typeof crypto.randomUUID === "function"
      ? crypto.randomUUID()
      : `${Date.now()}-${Math.random().toString(36).slice(2, 10)}`;
  return `cos-return-${rand}`;
}

export function ReturnCreateView({
  order,
  clientFactory,
}: ReturnCreateViewProps): React.JSX.Element {
  const router = useRouter();
  const client = React.useMemo(
    () => (clientFactory ? clientFactory() : createBrowserAfterSalesClient()),
    [clientFactory],
  );
  const eligibleItems = React.useMemo(
    () =>
      (order.items ?? []).filter(
        (item) =>
          Boolean(item.itemId) &&
          Math.max(0, (item.deliveredQty ?? 0) - (item.returnedQty ?? 0)) > 0,
      ),
    [order.items],
  );

  const [reason, setReason] = React.useState<ReasonValue>("DEFECTIVE");
  const [resolution, setResolution] = React.useState<ResolutionValue>("REFUND");
  const [selected, setSelected] = React.useState<Record<string, number>>(() => {
    const initial: Record<string, number> = {};
    if (eligibleItems.length === 1 && eligibleItems[0]?.itemId) {
      initial[eligibleItems[0].itemId] = 1;
    }
    return initial;
  });
  const [busy, setBusy] = React.useState(false);
  const [errorMsg, setErrorMsg] = React.useState<string | null>(null);
  const idemKeyRef = React.useRef<string | null>(null);

  async function handleSubmit(event: React.FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!order.orderId || busy) {
      return;
    }
    const items = Object.entries(selected)
      .filter(([, qty]) => qty > 0)
      .map(([orderItemId, quantity]) => ({ orderItemId, quantity }));
    if (items.length === 0) {
      setErrorMsg("Select at least one delivered item and quantity to return.");
      return;
    }

    setBusy(true);
    setErrorMsg(null);
    if (!idemKeyRef.current) {
      idemKeyRef.current = makeReturnKey();
    }
    try {
      const csrf = await client.getCsrfToken();
      const created = await client.createReturn(
        order.orderId,
        {
          reason,
          requestedResolution: resolution,
          items,
        },
        idemKeyRef.current,
        requireCsrfToken(csrf.csrfToken),
      );
      idemKeyRef.current = null;
      router.push(`/account/returns/${created.id}?orderId=${order.orderId}`);
      router.refresh();
    } catch (error) {
      setErrorMsg(
        error instanceof StorefrontApiError
          ? error.detail
          : "Could not submit your return request right now. Please try again.",
      );
    } finally {
      setBusy(false);
    }
  }

  return (
    <div
      className="space-y-6 rounded-[8px] border border-border bg-surface p-5 sm:p-6"
      data-slot="return-create-form"
    >
      <div className="space-y-1 border-b border-border pb-4">
        <Heading as="h2" variant="section">
          Return items from order {order.orderNumber}
        </Heading>
        <Text variant="muted" className="text-xs">
          Return window, customized-item rules, and exchange eligibility are enforced by the server
          against your order policy snapshot.
        </Text>
      </div>

      {errorMsg ? (
        <Alert tone="danger" title="Unable to submit return request" data-slot="return-error-alert">
          {errorMsg}
        </Alert>
      ) : null}

      {eligibleItems.length === 0 ? (
        <div className="space-y-3">
          <Text variant="muted" className="text-sm">
            No delivered items on this order are currently eligible for a new return request.
          </Text>
          <Button asChild variant="outline" size="sm">
            <Link href={`/account/orders/${order.orderId}`} prefetch={false}>
              Back to order
            </Link>
          </Button>
        </div>
      ) : (
        <form onSubmit={handleSubmit} className="space-y-5">
          <div className="grid grid-cols-1 gap-4 sm:grid-cols-2">
            <Field label="Reason for return" required disabled={busy}>
              <Select
                name="reason"
                value={reason}
                disabled={busy}
                onChange={(e) => {
                  setReason(e.target.value as ReasonValue);
                  idemKeyRef.current = null;
                }}
              >
                {RETURN_REASON_OPTIONS.map((opt) => (
                  <option key={opt.value} value={opt.value}>
                    {opt.label}
                  </option>
                ))}
              </Select>
            </Field>
            <Field label="Preferred resolution" required disabled={busy}>
              <Select
                name="requestedResolution"
                value={resolution}
                disabled={busy}
                onChange={(e) => {
                  setResolution(e.target.value as ResolutionValue);
                  idemKeyRef.current = null;
                }}
              >
                {RETURN_RESOLUTION_OPTIONS.map((opt) => (
                  <option key={opt.value} value={opt.value}>
                    {opt.label}
                  </option>
                ))}
              </Select>
            </Field>
          </div>

          <div className="space-y-3">
            <Text className="text-sm font-medium text-ink">Select items to return</Text>
            <ul className="space-y-3">
              {eligibleItems.map((item) => {
                const itemId = item.itemId!;
                const maxQty = Math.max(0, (item.deliveredQty ?? 0) - (item.returnedQty ?? 0));
                const qty = selected[itemId] ?? 0;
                const checked = qty > 0;
                return (
                  <li
                    key={itemId}
                    className="flex flex-wrap items-center justify-between gap-4 rounded-[6px] border border-border bg-surface-subtle p-4"
                  >
                    <Checkbox
                      checked={checked}
                      disabled={busy}
                      onChange={(e) => {
                        idemKeyRef.current = null;
                        setSelected((prev) => ({
                          ...prev,
                          [itemId]: e.target.checked ? 1 : 0,
                        }));
                      }}
                      label={`${item.title ?? "Order item"}${formatShopperVariantLabel(item.optionSignature) ? ` (${formatShopperVariantLabel(item.optionSignature)})` : ""} — max ${maxQty}`}
                    />
                    {checked ? (
                      <div className="w-24">
                        <Input
                          type="number"
                          aria-label={`Quantity to return for ${item.title ?? "item"}`}
                          min={1}
                          max={maxQty}
                          value={String(qty)}
                          disabled={busy}
                          onChange={(e) => {
                            const next = Number.parseInt(e.target.value, 10);
                            idemKeyRef.current = null;
                            setSelected((prev) => ({
                              ...prev,
                              [itemId]: Number.isFinite(next)
                                ? Math.min(Math.max(1, next), maxQty)
                                : 1,
                            }));
                          }}
                        />
                      </div>
                    ) : null}
                  </li>
                );
              })}
            </ul>
          </div>

          <div className="flex flex-wrap justify-end gap-2">
            <Button asChild variant="outline" disabled={busy}>
              <Link href={`/account/orders/${order.orderId}`} prefetch={false}>
                Cancel
              </Link>
            </Button>
            <Button
              type="submit"
              variant="primary"
              loading={busy}
              loadingText="Submitting"
              data-slot="submit-return-btn"
            >
              Submit return request
            </Button>
          </div>
        </form>
      )}
    </div>
  );
}
