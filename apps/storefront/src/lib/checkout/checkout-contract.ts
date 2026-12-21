import type {
  CheckoutQuoteResponse,
  CreateCustomerAddressRequest,
  CustomerAddressResponse,
  CustomerProfileResponse,
  GuestAddressInput,
  MinorMoney,
  PlaceOrderRequest,
  ServiceabilityResponse,
} from "@commerceos/api-client";

export type CheckoutPaymentMethod = "PREPAID" | "COD";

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

export interface QuoteDeltaComparison {
  readonly previousGrandTotalMinor: number;
  readonly nextGrandTotalMinor: number;
  readonly changedFields: readonly string[];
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
  const changed: string[] = [];
  if (
    readMoneyMinor(previous.merchandiseSubtotal) !== readMoneyMinor(next.merchandiseSubtotal) ||
    readMoneyMinor(previous.merchandisePayable) !== readMoneyMinor(next.merchandisePayable)
  ) {
    changed.push("Merchandise total updated");
  }
  if (readMoneyMinor(previous.merchandiseDiscount) !== readMoneyMinor(next.merchandiseDiscount)) {
    changed.push("Coupon or merchandise discount updated");
  }
  if (readMoneyMinor(previous.shippingPayable) !== readMoneyMinor(next.shippingPayable)) {
    changed.push("Shipping charge updated");
  }
  if (readMoneyMinor(previous.codFee) !== readMoneyMinor(next.codFee)) {
    changed.push("Cash on Delivery fee updated");
  }
  if (readMoneyMinor(previous.totalGst) !== readMoneyMinor(next.totalGst)) {
    changed.push("GST tax breakdown updated");
  }
  const prevGrand = readMoneyMinor(previous.grandTotalPayable);
  const nextGrand = readMoneyMinor(next.grandTotalPayable);
  if (prevGrand !== nextGrand && changed.length === 0) {
    changed.push("Final payable total updated");
  }
  if (changed.length === 0) {
    return null;
  }
  return {
    previousGrandTotalMinor: prevGrand,
    nextGrandTotalMinor: nextGrand,
    changedFields: changed,
  };
}

export type {
  CheckoutQuoteResponse,
  CreateCustomerAddressRequest,
  CustomerAddressResponse,
  CustomerProfileResponse,
  GuestAddressInput,
  PlaceOrderRequest,
  ServiceabilityResponse,
};
