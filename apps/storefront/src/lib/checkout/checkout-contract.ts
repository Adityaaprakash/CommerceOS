import type {
  CheckoutQuoteResponse,
  CreateCustomerAddressRequest,
  CustomerAddressResponse,
  CustomerProfileResponse,
  GuestAddressInput,
  MinorMoney,
  OrderPlacementResponse,
  OrderSummaryAddonView,
  OrderSummaryLineView,
  PlaceOrderRequest,
  ServiceabilityResponse,
} from "@commerceos/api-client";

export type CheckoutPaymentMethod = "PREPAID" | "COD";
export type OrderPlacementStatus = NonNullable<OrderPlacementResponse["status"]>;
export type OrderPlacementCodCollectionStatus = NonNullable<
  OrderPlacementResponse["codCollectionStatus"]
>;
export type OrderOwnershipType = NonNullable<OrderPlacementResponse["ownershipType"]>;

export interface CheckoutContactFormValues {
  readonly recipientName: string;
  readonly email: string;
  readonly phone: string;
}

export interface CheckoutAddressFormValues {
  readonly line1: string;
  readonly line2: string;
  readonly city: string;
  readonly stateCode: string;
  readonly postalCode: string;
  readonly country: "IN";
}

export type CheckoutServiceabilityStatus =
  | "IDLE"
  | "CHECKING"
  | "SERVICEABLE"
  | "UNSERVICEABLE"
  | "INVALID_PIN"
  | "PROVIDER_UNAVAILABLE";

export interface CheckoutServiceabilityState {
  readonly status: CheckoutServiceabilityStatus;
  readonly postalCode: string | null;
  readonly serviceable: boolean;
  readonly codAvailable: boolean;
  readonly message: string | null;
}

export interface QuoteDeltaRow {
  readonly key: string;
  readonly label: string;
  readonly previousMinor: number;
  readonly nextMinor: number;
  readonly deltaMinor: number;
  readonly kind: "subtotal" | "discount" | "charge" | "total";
}

export interface QuoteDeltaComparison {
  readonly previousGrandTotalMinor: number;
  readonly nextGrandTotalMinor: number;
  readonly changedFields: readonly string[];
  readonly rows: readonly QuoteDeltaRow[];
  readonly previousPaymentMethod: CheckoutPaymentMethod | null;
  readonly nextPaymentMethod: CheckoutPaymentMethod | null;
}

/**
 * Non-secret typed handoff emitted when an order is created in Phase 8E.4 and consumed
 * by Razorpay payment initiation / confirmation flows in Phase 8E.5.
 */
export interface Phase8E5PaymentHandoff {
  readonly orderId: string;
  readonly orderNumber: string;
  readonly ownershipType: OrderOwnershipType;
  readonly paymentMethod: CheckoutPaymentMethod;
  readonly status: OrderPlacementStatus;
  readonly currency: "INR";
  readonly grandTotalMinor: number;
  readonly codCollectionStatus: OrderPlacementCodCollectionStatus | null;
  readonly placedAt: string | null;
  readonly reservationExpiresAt: string | null;
  readonly idempotentReplay: boolean;
}

export function createPhase8E5PaymentHandoff(
  order: OrderPlacementResponse,
): Phase8E5PaymentHandoff | null {
  if (!order.orderId || !order.orderNumber || !order.paymentMethod || !order.status) {
    return null;
  }
  return {
    orderId: order.orderId,
    orderNumber: order.orderNumber,
    ownershipType: order.ownershipType ?? "GUEST",
    paymentMethod: order.paymentMethod,
    status: order.status,
    currency: "INR",
    grandTotalMinor:
      typeof order.grandTotalPaise === "number" && Number.isSafeInteger(order.grandTotalPaise)
        ? Math.max(0, order.grandTotalPaise)
        : 0,
    codCollectionStatus: order.codCollectionStatus ?? null,
    placedAt: order.placedAt ?? null,
    reservationExpiresAt: order.reservationExpiresAt ?? null,
    idempotentReplay: Boolean(order.idempotentReplay),
  };
}

/**
 * Non-secret typed submission handoff prepared in Phase 8E.3 and consumed in Phase 8E.4
 * when submitting an atomic order placement request (`POST /api/v1/checkout/orders`).
 */
export interface Phase8E4OrderSubmissionHandoff {
  readonly quoteId: string;
  readonly cartId: string;
  readonly cartVersion: number;
  readonly createdAt: string;
  readonly expiresAt: string;
  readonly paymentMethod: CheckoutPaymentMethod;
  readonly placeOrderRequest: PlaceOrderRequest;
  readonly expectedGrandTotal: MinorMoney;
  readonly deliverySummary: {
    readonly recipientName: string;
    readonly phone: string;
    readonly line1: string;
    readonly city: string;
    readonly stateCode: string;
    readonly postalCode: string;
  };
}

export interface AuthenticatedCheckoutAccountState {
  readonly authenticated: boolean;
  readonly profile: CustomerProfileResponse | null;
  readonly addresses: readonly CustomerAddressResponse[];
  readonly selectedAddressId: string | null;
}

export interface IndiaStateOption {
  readonly code: string;
  readonly label: string;
}

/** Matches CustomerInputPolicy.VALID_INDIA_STATE_CODES for UI selection while supporting GST codes too. */
export const INDIA_STATE_OPTIONS: readonly IndiaStateOption[] = [
  { code: "AN", label: "Andaman & Nicobar Islands (AN)" },
  { code: "AP", label: "Andhra Pradesh (AP)" },
  { code: "AR", label: "Arunachal Pradesh (AR)" },
  { code: "AS", label: "Assam (AS)" },
  { code: "BR", label: "Bihar (BR)" },
  { code: "CH", label: "Chandigarh (CH)" },
  { code: "CG", label: "Chhattisgarh (CG)" },
  { code: "DH", label: "Dadra & Nagar Haveli and Daman & Diu (DH)" },
  { code: "DD", label: "Daman & Diu (DD)" },
  { code: "DL", label: "Delhi (DL)" },
  { code: "GA", label: "Goa (GA)" },
  { code: "GJ", label: "Gujarat (GJ)" },
  { code: "HR", label: "Haryana (HR)" },
  { code: "HP", label: "Himachal Pradesh (HP)" },
  { code: "JK", label: "Jammu & Kashmir (JK)" },
  { code: "JH", label: "Jharkhand (JH)" },
  { code: "KA", label: "Karnataka (KA)" },
  { code: "KL", label: "Kerala (KL)" },
  { code: "LA", label: "Ladakh (LA)" },
  { code: "LD", label: "Lakshadweep (LD)" },
  { code: "MP", label: "Madhya Pradesh (MP)" },
  { code: "MH", label: "Maharashtra (MH)" },
  { code: "MN", label: "Manipur (MN)" },
  { code: "ML", label: "Meghalaya (ML)" },
  { code: "MZ", label: "Mizoram (MZ)" },
  { code: "NL", label: "Nagaland (NL)" },
  { code: "OD", label: "Odisha (OD)" },
  { code: "OR", label: "Odisha (OR)" },
  { code: "PY", label: "Puducherry (PY)" },
  { code: "PB", label: "Punjab (PB)" },
  { code: "RJ", label: "Rajasthan (RJ)" },
  { code: "SK", label: "Sikkim (SK)" },
  { code: "TN", label: "Tamil Nadu (TN)" },
  { code: "TS", label: "Telangana (TS)" },
  { code: "TR", label: "Tripura (TR)" },
  { code: "UP", label: "Uttar Pradesh (UP)" },
  { code: "UK", label: "Uttarakhand (UK)" },
  { code: "UT", label: "Uttarakhand (UT)" },
  { code: "WB", label: "West Bengal (WB)" },
];

export const VALID_INDIA_STATE_CODES: ReadonlySet<string> = new Set([
  "01",
  "02",
  "03",
  "04",
  "05",
  "06",
  "07",
  "08",
  "09",
  "10",
  "11",
  "12",
  "13",
  "14",
  "15",
  "16",
  "17",
  "18",
  "19",
  "20",
  "21",
  "22",
  "23",
  "24",
  "25",
  "26",
  "27",
  "28",
  "29",
  "30",
  "31",
  "32",
  "33",
  "34",
  "35",
  "36",
  "37",
  "38",
  "97",
  ...INDIA_STATE_OPTIONS.map((o) => o.code),
]);

export function readMoneyMinor(raw: { amountMinor?: number } | undefined): number {
  return typeof raw?.amountMinor === "number" && Number.isSafeInteger(raw.amountMinor)
    ? Math.max(0, raw.amountMinor)
    : 0;
}

export function detectQuoteFinancialDelta(
  previous: CheckoutQuoteResponse | null,
  next: CheckoutQuoteResponse | null,
): QuoteDeltaComparison | null {
  if (!previous || !next || previous.quoteId === next.quoteId) {
    return null;
  }
  const prevSubtotal = readMoneyMinor(previous.merchandiseSubtotal);
  const nextSubtotal = readMoneyMinor(next.merchandiseSubtotal);
  const prevDiscount = readMoneyMinor(previous.merchandiseDiscount);
  const nextDiscount = readMoneyMinor(next.merchandiseDiscount);
  const prevShipping = readMoneyMinor(previous.shippingPayable);
  const nextShipping = readMoneyMinor(next.shippingPayable);
  const prevCod = readMoneyMinor(previous.codPayable) || readMoneyMinor(previous.codFee);
  const nextCod = readMoneyMinor(next.codPayable) || readMoneyMinor(next.codFee);
  const prevGst = readMoneyMinor(previous.totalGst);
  const nextGst = readMoneyMinor(next.totalGst);
  const prevGrand = readMoneyMinor(previous.grandTotalPayable);
  const nextGrand = readMoneyMinor(next.grandTotalPayable);

  const changed: string[] = [];
  if (
    prevSubtotal !== nextSubtotal ||
    readMoneyMinor(previous.merchandisePayable) !== readMoneyMinor(next.merchandisePayable)
  ) {
    changed.push("Merchandise total updated");
  }
  if (prevDiscount !== nextDiscount) {
    changed.push("Coupon or merchandise discount updated");
  }
  if (prevShipping !== nextShipping) {
    changed.push("Shipping charge updated");
  }
  if (prevCod !== nextCod) {
    changed.push("Cash on Delivery fee updated");
  }
  if (prevGst !== nextGst) {
    changed.push("GST tax breakdown updated");
  }
  if (prevGrand !== nextGrand && changed.length === 0) {
    changed.push("Final payable total updated");
  }
  if (changed.length === 0) {
    return null;
  }

  const rows: QuoteDeltaRow[] = [
    {
      key: "merchandiseSubtotal",
      label: "Merchandise subtotal",
      previousMinor: prevSubtotal,
      nextMinor: nextSubtotal,
      deltaMinor: nextSubtotal - prevSubtotal,
      kind: "subtotal",
    },
    ...(prevDiscount > 0 || nextDiscount > 0
      ? [
          {
            key: "merchandiseDiscount",
            label: "Coupon discount",
            previousMinor: prevDiscount,
            nextMinor: nextDiscount,
            deltaMinor: nextDiscount - prevDiscount,
            kind: "discount" as const,
          },
        ]
      : []),
    {
      key: "shippingPayable",
      label: "Shipping",
      previousMinor: prevShipping,
      nextMinor: nextShipping,
      deltaMinor: nextShipping - prevShipping,
      kind: "charge",
    },
    ...(prevCod > 0 || nextCod > 0
      ? [
          {
            key: "codPayable",
            label: "COD fee",
            previousMinor: prevCod,
            nextMinor: nextCod,
            deltaMinor: nextCod - prevCod,
            kind: "charge" as const,
          },
        ]
      : []),
    {
      key: "totalGst",
      label: "GST",
      previousMinor: prevGst,
      nextMinor: nextGst,
      deltaMinor: nextGst - prevGst,
      kind: "charge",
    },
    {
      key: "grandTotalPayable",
      label: "Grand total payable",
      previousMinor: prevGrand,
      nextMinor: nextGrand,
      deltaMinor: nextGrand - prevGrand,
      kind: "total",
    },
  ];

  return {
    previousGrandTotalMinor: prevGrand,
    nextGrandTotalMinor: nextGrand,
    changedFields: changed,
    rows,
    previousPaymentMethod: previous.paymentMethod ?? null,
    nextPaymentMethod: next.paymentMethod ?? null,
  };
}

export type {
  CheckoutQuoteResponse,
  CreateCustomerAddressRequest,
  CustomerAddressResponse,
  CustomerProfileResponse,
  GuestAddressInput,
  OrderPlacementResponse,
  OrderSummaryAddonView,
  OrderSummaryLineView,
  PlaceOrderRequest,
  ServiceabilityResponse,
};
