import * as React from "react";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { Link } from "react-router";
import type {
  AddonSelectionInput,
  ExchangeResponse,
  MerchantOrderDetailResponse,
  MerchantOrderLineView,
  ProductAddonBindingResponse,
  ReturnLineView,
  ReturnResponse,
  VariantResponse,
} from "@commerceos/api-client";
import { Alert, Button, Checkbox, Dialog, Field, Input, Select } from "@commerceos/ui";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { getMerchantErrorMessage, isMerchantApiError } from "../../../lib/api/errors";
import { merchantQueryKeys } from "../../../lib/query/query-keys";
import { getProductAddons } from "../../catalog/api/addons-api";
import { listCatalogProducts, listProductVariants } from "../../catalog/api/catalog-api";
import { formatOrderMoney } from "../../orders/order-format";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import { createReplacementExchange } from "../api/returns-api";
import { computeExchangeTargetUnitPricePaise } from "../returns-format";

export interface ReplacementExchangeDialogProps {
  readonly open: boolean;
  readonly returnRequest: ReturnResponse | null;
  readonly order: MerchantOrderDetailResponse | undefined;
  readonly orderLinesById: ReadonlyMap<string, MerchantOrderLineView>;
  readonly tenantId: string;
  readonly onClose: () => void;
  readonly onCompleted: (exchange: ExchangeResponse) => void;
}

export function ReplacementExchangeDialog(props: ReplacementExchangeDialogProps) {
  if (!props.open || !props.returnRequest) return null;
  return (
    <ReplacementExchangeDialogBody
      key={props.returnRequest.id ?? "exchange"}
      {...props}
      returnRequest={props.returnRequest}
    />
  );
}

function buildInitialAddonValues(
  bindings: readonly ProductAddonBindingResponse[],
  orderLine: MerchantOrderLineView | undefined,
): Record<string, string> {
  const byCode = new Map<string, string>();
  for (const originalAddon of orderLine?.addons ?? []) {
    if (originalAddon.addonCode) {
      byCode.set(originalAddon.addonCode, originalAddon.inputValue ?? "SELECTED");
    }
  }
  const init: Record<string, string> = {};
  for (const binding of bindings) {
    if (!binding.addonId || !binding.active) continue;
    const matched = binding.code ? byCode.get(binding.code) : undefined;
    if (matched !== undefined) {
      init[binding.addonId] = matched;
    } else if (binding.constraints?.required) {
      init[binding.addonId] = binding.type === "OPTION_COMPONENT" ? "SELECTED" : "";
    }
  }
  return init;
}

function ReplacementExchangeDialogBody({
  open,
  returnRequest,
  order,
  orderLinesById,
  tenantId,
  onClose,
  onCompleted,
}: ReplacementExchangeDialogProps & { readonly returnRequest: ReturnResponse }) {
  const { apiClient } = useMerchantRuntime();
  const { captureRequestScope, isScopeCurrent, beginPendingMutation } = useMerchantWorkspace();
  const queryClient = useQueryClient();

  const eligibleReturnItems = React.useMemo(
    () =>
      (returnRequest.items ?? []).filter((item) => {
        if (!item.id || (item.inspectedQuantity ?? 0) < 1) return false;
        const orderLine = item.orderItemId ? orderLinesById.get(item.orderItemId) : undefined;
        if (!orderLine) return true;
        return (orderLine.returnedQty ?? 0) - (orderLine.replacementQty ?? 0) >= 1;
      }),
    [orderLinesById, returnRequest.items],
  );

  const [selectedReturnItemId, setSelectedReturnItemId] = React.useState<string>(
    () => eligibleReturnItems[0]?.id ?? "",
  );
  const currentItem: ReturnLineView | undefined =
    eligibleReturnItems.find((item) => item.id === selectedReturnItemId) ?? eligibleReturnItems[0];
  const currentOrderLine = currentItem?.orderItemId
    ? orderLinesById.get(currentItem.orderItemId)
    : undefined;

  const productsQuery = useQuery({
    queryKey: [...merchantQueryKeys.tenant(tenantId).products(), "exchange-targets"] as const,
    queryFn: ({ signal }) =>
      listCatalogProducts(apiClient, { status: "PUBLISHED", limit: 100 }, signal),
    enabled: open && Boolean(tenantId),
    retry: false,
  });

  const publishedProducts = productsQuery.data?.items ?? [];
  const [selectedProductId, setSelectedProductId] = React.useState<string>(
    () => currentOrderLine?.productId ?? "",
  );
  const effectiveProductId = selectedProductId || (publishedProducts[0]?.id ?? "");

  const variantsQuery = useQuery({
    queryKey: [
      ...merchantQueryKeys.tenant(tenantId).productDetail(effectiveProductId || "none"),
      "variants",
    ] as const,
    queryFn: ({ signal }) => listProductVariants(apiClient, effectiveProductId, signal),
    enabled: open && Boolean(tenantId && effectiveProductId),
    retry: false,
  });

  const addonsQuery = useQuery({
    queryKey: [
      ...merchantQueryKeys.tenant(tenantId).productDetail(effectiveProductId || "none"),
      "addons",
    ] as const,
    queryFn: ({ signal }) => getProductAddons(apiClient, effectiveProductId, signal),
    enabled: open && Boolean(tenantId && effectiveProductId),
    retry: false,
  });

  const activeVariants: readonly VariantResponse[] = React.useMemo(
    () => (variantsQuery.data?.items ?? []).filter((v) => v.active !== false && v.id),
    [variantsQuery.data?.items],
  );
  const activeBindings: readonly ProductAddonBindingResponse[] = React.useMemo(
    () => (addonsQuery.data?.bindings ?? []).filter((b) => b.active !== false && b.addonId),
    [addonsQuery.data?.bindings],
  );

  const [selectedVariantId, setSelectedVariantId] = React.useState<string>("");
  const defaultVariant =
    activeVariants.find(
      (v) =>
        v.id !== currentOrderLine?.variantId && v.pricePaise === currentOrderLine?.unitPricePaise,
    ) ??
    activeVariants.find((v) => v.id === currentOrderLine?.variantId) ??
    activeVariants[0];
  const effectiveVariant = activeVariants.find((v) => v.id === selectedVariantId) ?? defaultVariant;

  const [addonOverrides, setAddonOverrides] = React.useState<Record<string, string>>({});

  const defaultAddonInputs = React.useMemo(
    () => buildInitialAddonValues(activeBindings, currentOrderLine),
    [activeBindings, currentOrderLine],
  );

  const addonInputs = React.useMemo(
    () => ({ ...defaultAddonInputs, ...addonOverrides }),
    [defaultAddonInputs, addonOverrides],
  );

  const selectedAddonPrices = React.useMemo(() => {
    const prices: number[] = [];
    for (const binding of activeBindings) {
      if (!binding.addonId) continue;
      const val = addonInputs[binding.addonId];
      if (val !== undefined && val !== "") {
        prices.push(binding.pricePaise ?? 0);
      }
    }
    return prices;
  }, [activeBindings, addonInputs]);

  const originalUnitPricePaise = currentOrderLine?.configuredUnitPricePaise ?? null;
  const targetUnitPricePaise = computeExchangeTargetUnitPricePaise(
    effectiveVariant?.pricePaise,
    selectedAddonPrices,
  );
  const pricesMatch =
    originalUnitPricePaise !== null &&
    targetUnitPricePaise !== null &&
    originalUnitPricePaise === targetUnitPricePaise;

  const [validationError, setValidationError] = React.useState<string | null>(null);
  const [submitError, setSubmitError] = React.useState<string | null>(null);
  const [uncertain, setUncertain] = React.useState(false);
  const [outcome, setOutcome] = React.useState<ExchangeResponse | null>(null);
  const idempKeyRef = React.useRef<string | null>(null);

  const mutation = useMutation({
    mutationFn: async (input: {
      readonly returnItemId: string;
      readonly targetVariantId: string;
      readonly quantity: number;
      readonly addonSelections: AddonSelectionInput[];
    }) => {
      if (!returnRequest.id) throw new Error("Missing return request identifier.");
      if (!idempKeyRef.current) {
        if (typeof crypto.randomUUID !== "function") {
          throw new Error("Could not generate idempotency key. Refresh and try again.");
        }
        idempKeyRef.current = `merch-exch-${crypto.randomUUID()}`;
      }
      const scope = captureRequestScope();
      const release = beginPendingMutation(tenantId);
      try {
        const res = await createReplacementExchange(
          apiClient,
          returnRequest.id,
          {
            returnItemId: input.returnItemId,
            targetVariantId: input.targetVariantId,
            quantity: input.quantity,
            addonSelections: input.addonSelections,
          },
          idempKeyRef.current,
        );
        return { res, scope };
      } finally {
        release();
      }
    },
    onSuccess: async ({ res, scope }) => {
      if (!isScopeCurrent(scope)) return;
      await Promise.all([
        queryClient.invalidateQueries({ queryKey: merchantQueryKeys.tenant(tenantId).returns() }),
        returnRequest.id
          ? queryClient.invalidateQueries({
              queryKey: merchantQueryKeys.tenant(tenantId).returnDetail(returnRequest.id),
            })
          : Promise.resolve(),
        queryClient.invalidateQueries({ queryKey: merchantQueryKeys.tenant(tenantId).exchanges() }),
        queryClient.invalidateQueries({ queryKey: merchantQueryKeys.tenant(tenantId).orders() }),
        returnRequest.orderId
          ? queryClient.invalidateQueries({
              queryKey: merchantQueryKeys.tenant(tenantId).orderDetail(returnRequest.orderId),
            })
          : Promise.resolve(),
        returnRequest.orderId
          ? queryClient.invalidateQueries({
              queryKey: merchantQueryKeys.tenant(tenantId).orderReturns(returnRequest.orderId),
            })
          : Promise.resolve(),
        queryClient.invalidateQueries({ queryKey: merchantQueryKeys.tenant(tenantId).inventory() }),
      ]);
      setOutcome(res);
      onCompleted(res);
    },
    onError: (err) => {
      if (isMerchantApiError(err) && (err.kind === "NETWORK" || err.status >= 500)) {
        setUncertain(true);
      } else {
        idempKeyRef.current = null;
      }
      setSubmitError(getMerchantErrorMessage(err));
    },
  });

  function handleSubmit(event: React.FormEvent) {
    event.preventDefault();
    if (uncertain || mutation.isPending || outcome) return;
    setValidationError(null);
    setSubmitError(null);

    if (!currentItem?.id || !currentItem.inspectedQuantity) {
      setValidationError("No inspected return item is eligible for an equal-price exchange.");
      return;
    }
    if (!effectiveVariant?.id) {
      setValidationError("Select an active target replacement variant.");
      return;
    }
    if (!pricesMatch) {
      setValidationError(
        "Equal-price exchanges require exact unit price parity between the returned line and replacement SKU + add-ons.",
      );
      return;
    }

    const selections: AddonSelectionInput[] = [];
    for (const binding of activeBindings) {
      if (!binding.addonId) continue;
      const val = addonInputs[binding.addonId]?.trim() ?? "";
      if (binding.constraints?.required && !val) {
        setValidationError(`Required customization "${binding.label ?? binding.code}" is missing.`);
        return;
      }
      if (val) {
        selections.push({
          addonId: binding.addonId,
          inputValue: binding.type === "OPTION_COMPONENT" ? undefined : val,
        });
      }
    }

    mutation.mutate({
      returnItemId: currentItem.id,
      targetVariantId: effectiveVariant.id,
      quantity: currentItem.inspectedQuantity,
      addonSelections: selections,
    });
  }

  return (
    <Dialog
      open={open}
      onClose={() => {
        if (!mutation.isPending) onClose();
      }}
      title="Create equal-price replacement exchange"
      description="Reserves fresh inventory immediately and creates a linked ₹0 replacement order only when the configured unit price matches cleanly."
      footer={
        outcome ? (
          <Button variant="primary" size="md" onClick={onClose}>
            Done
          </Button>
        ) : (
          <>
            <Button variant="outline" size="md" onClick={onClose} disabled={mutation.isPending}>
              Cancel
            </Button>
            {uncertain ? (
              <Button
                variant="primary"
                size="md"
                onClick={() => {
                  void queryClient.invalidateQueries({
                    queryKey: merchantQueryKeys.tenant(tenantId).exchanges(),
                  });
                  onClose();
                }}
              >
                Refresh exchange state
              </Button>
            ) : (
              <Button
                type="submit"
                form="replacement-exchange-form"
                variant="primary"
                size="md"
                loading={mutation.isPending}
                disabled={
                  eligibleReturnItems.length === 0 ||
                  variantsQuery.isLoading ||
                  addonsQuery.isLoading ||
                  !pricesMatch
                }
              >
                Confirm replacement exchange
              </Button>
            )}
          </>
        )
      }
    >
      {outcome ? (
        <div className="space-y-4">
          {outcome.status === "STOCK_UNAVAILABLE_REFUND_FALLBACK" ? (
            <Alert tone="warning" title="Replacement stock unavailable — refund fallback pending">
              {outcome.fallbackReason ??
                "Replacement variant lacked available stock at the active warehouse origin. No replacement order was created; the return obligation is now eligible for refund execution."}
            </Alert>
          ) : (
            <Alert tone="info" title="Zero-total replacement order created">
              Replacement order{" "}
              {outcome.replacementOrderId ? (
                <Link
                  to={`/orders/${outcome.replacementOrderId}`}
                  className="font-mono font-semibold underline"
                  onClick={onClose}
                >
                  {outcome.replacementOrderDisplayNumber ?? outcome.replacementOrderId}
                </Link>
              ) : (
                <span className="font-mono font-semibold">
                  {outcome.replacementOrderDisplayNumber ?? "created"}
                </span>
              )}{" "}
              is confirmed with fresh inventory allocated cleanly for fulfilment.
            </Alert>
          )}
        </div>
      ) : (
        <form id="replacement-exchange-form" onSubmit={handleSubmit} className="space-y-4">
          {uncertain ? (
            <Alert tone="warning" title="Uncertain exchange outcome">
              Connection timed out before confirmation. Refresh exchanges and orders before retrying
              to avoid creating duplicate replacement orders.
            </Alert>
          ) : null}

          {submitError ? (
            <Alert tone="danger" title="Exchange rejected">
              {submitError}
            </Alert>
          ) : null}

          {validationError ? (
            <Alert tone="danger" title="Cannot submit exchange">
              {validationError}
            </Alert>
          ) : null}

          <Field id="exchange-return-item" label="Inspected return line" required>
            <Select
              aria-label="Inspected return line"
              value={currentItem?.id ?? ""}
              onChange={(event) => {
                setSelectedReturnItemId(event.target.value);
                setValidationError(null);
              }}
            >
              {eligibleReturnItems.map((item) => {
                const line = item.orderItemId ? orderLinesById.get(item.orderItemId) : undefined;
                return (
                  <option key={item.id} value={item.id}>
                    {line?.title ?? item.orderItemId} ({line?.sku ?? "SKU"} · qty{" "}
                    {item.inspectedQuantity ?? 0})
                  </option>
                );
              })}
            </Select>
          </Field>

          <Field id="exchange-target-product" label="Replacement product" required>
            <Select
              aria-label="Replacement product"
              value={effectiveProductId}
              onChange={(event) => {
                setSelectedProductId(event.target.value);
                setSelectedVariantId("");
                setAddonOverrides({});
                setValidationError(null);
              }}
              disabled={productsQuery.isLoading}
            >
              {publishedProducts.map((p) => (
                <option key={p.id} value={p.id}>
                  {p.title ?? p.slug ?? p.id}
                </option>
              ))}
            </Select>
          </Field>

          <Field id="exchange-target-variant" label="Replacement variant / size" required>
            <Select
              aria-label="Replacement variant"
              value={effectiveVariant?.id ?? ""}
              onChange={(event) => {
                setSelectedVariantId(event.target.value);
                setValidationError(null);
              }}
              disabled={variantsQuery.isLoading || activeVariants.length === 0}
            >
              {activeVariants.map((variant) => (
                <option key={variant.id} value={variant.id}>
                  {variant.sku}
                  {variant.optionSignature ? ` · ${variant.optionSignature}` : ""} —{" "}
                  {formatOrderMoney(variant.pricePaise, order?.currency ?? "INR")}
                </option>
              ))}
            </Select>
          </Field>

          {activeBindings.length > 0 ? (
            <div className="space-y-3 rounded-[6px] border border-border bg-surface-subtle/40 p-3">
              <p className="text-xs font-semibold text-ink">
                Replacement customization add-ons (included in unit price parity)
              </p>
              {activeBindings.map((binding) => {
                if (!binding.addonId) return null;
                const addonId = binding.addonId;
                const currentVal = addonInputs[addonId] ?? "";
                if (binding.type === "OPTION_COMPONENT") {
                  return (
                    <Checkbox
                      key={addonId}
                      label={`${binding.label ?? binding.code} (+${formatOrderMoney(binding.pricePaise ?? 0, order?.currency ?? "INR")})`}
                      checked={Boolean(currentVal)}
                      disabled={Boolean(binding.constraints?.required)}
                      onChange={(event) =>
                        setAddonOverrides((prev) => ({
                          ...prev,
                          [addonId]: event.target.checked ? "SELECTED" : "",
                        }))
                      }
                    />
                  );
                }
                return (
                  <Field
                    key={addonId}
                    id={`ex-addon-${addonId}`}
                    label={`${binding.label ?? binding.code} (+${formatOrderMoney(binding.pricePaise ?? 0, order?.currency ?? "INR")})`}
                    required={Boolean(binding.constraints?.required)}
                  >
                    <Input
                      value={currentVal}
                      onChange={(event) =>
                        setAddonOverrides((prev) => ({
                          ...prev,
                          [addonId]: event.target.value,
                        }))
                      }
                      placeholder={
                        binding.type === "NUMBER" ? "Enter number (e.g. 07)" : "Enter custom text"
                      }
                    />
                  </Field>
                );
              })}
            </div>
          ) : null}

          <div
            className={`rounded-[6px] border p-3 text-xs ${
              pricesMatch
                ? "border-border bg-surface-subtle/40 text-ink"
                : "border-danger/40 bg-danger/5 text-danger"
            }`}
          >
            <div className="flex flex-wrap justify-between gap-2">
              <span>Original unit price:</span>
              <span className="cos-tabular font-semibold">
                {formatOrderMoney(originalUnitPricePaise, order?.currency ?? "INR")}
              </span>
            </div>
            <div className="mt-1 flex flex-wrap justify-between gap-2">
              <span>Selected target unit price:</span>
              <span className="cos-tabular font-semibold">
                {formatOrderMoney(targetUnitPricePaise, order?.currency ?? "INR")}
              </span>
            </div>
            {!pricesMatch ? (
              <p className="mt-2">
                Prices do not match. Choose an equal-price variant/add-on configuration or process a
                refund once eligible.
              </p>
            ) : null}
          </div>
        </form>
      )}
    </Dialog>
  );
}
