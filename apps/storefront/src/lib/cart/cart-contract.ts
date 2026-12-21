import type {
  AddCartItemRequest,
  AddonSelectionInput,
  CartCouponEvaluationSummary,
  CartItemResponse,
  CartResponse,
  CartSelectionView,
  CartWarningView,
  MinorMoney,
} from "@commerceos/api-client";
import { validateItemQuantity, type Phase8ECartHandoff } from "../storefront/purchase-readiness";

export type CartServiceStatus = "EMPTY" | "READY" | "EXPIRED" | "UNAVAILABLE";

export interface CartSelectionModel {
  readonly addonId: string;
  readonly code: string;
  readonly type: "TEXT" | "NUMBER" | "OPTION_COMPONENT";
  readonly label: string;
  readonly normalizedValue: string;
  readonly unitPriceDeltaMinor: number;
  readonly componentVariantId: string | null;
}

export interface CartWarningModel {
  readonly itemId: string | null;
  readonly productId: string | null;
  readonly variantId: string | null;
  readonly reasonCode: string;
  readonly requestedQuantity: number;
  readonly retainedQuantity: number;
  readonly message: string;
}

export interface CartItemModel {
  readonly itemId: string;
  readonly productId: string;
  readonly productTitle: string;
  readonly productSlug: string;
  readonly variantId: string;
  readonly sku: string;
  readonly optionSignature: string;
  readonly quantity: number;
  readonly configurationHash: string;
  readonly selections: readonly CartSelectionModel[];
  readonly baseUnitPrice: MinorMoney;
  readonly addonUnitDelta: MinorMoney;
  readonly configuredUnitPrice: MinorMoney;
  readonly lineSubtotal: MinorMoney;
  readonly lineDiscount: MinorMoney;
  readonly estimatedLineTax: MinorMoney;
  readonly estimatedLineTotal: MinorMoney;
  readonly available: boolean;
  readonly availableQuantity: number;
  readonly version: number;
}

export interface CartCouponModel {
  readonly appliedCode: string;
  readonly eligible: boolean;
  readonly discountType: "FIXED" | "PERCENTAGE" | "FREE_SHIPPING" | null;
  readonly eligibleBasis: MinorMoney;
  readonly discountAmount: MinorMoney;
  readonly rejectionReason: string | null;
}

export interface CartSnapshot {
  readonly cartId: string | null;
  readonly guestCart: boolean;
  readonly status: string;
  readonly version: number;
  readonly expiresAt: string | null;
  readonly appliedCouponCode: string | null;
  readonly coupon: CartCouponModel | null;
  readonly items: readonly CartItemModel[];
  readonly totalUnits: number;
  readonly merchandiseSubtotal: MinorMoney;
  readonly discountTotal: MinorMoney;
  readonly estimatedTaxTotal: MinorMoney;
  readonly estimatedGrandTotal: MinorMoney;
  readonly gstRegistrationType: string;
  readonly pricingMode: string;
  readonly pricingAuthoritativeEstimate: boolean;
  readonly warnings: readonly CartWarningModel[];
}

export interface CartBootstrapState {
  readonly status: CartServiceStatus;
  readonly cart: CartSnapshot | null;
  readonly needsCookieClear: boolean;
}

const ZERO_INR: MinorMoney = { amountMinor: 0, currency: "INR" };

export const EMPTY_CART_SNAPSHOT: CartSnapshot = {
  cartId: null,
  guestCart: true,
  status: "EMPTY",
  version: 0,
  expiresAt: null,
  appliedCouponCode: null,
  coupon: null,
  items: [],
  totalUnits: 0,
  merchandiseSubtotal: ZERO_INR,
  discountTotal: ZERO_INR,
  estimatedTaxTotal: ZERO_INR,
  estimatedGrandTotal: ZERO_INR,
  gstRegistrationType: "UNREGISTERED",
  pricingMode: "STOREFRONT_PREVIEW",
  pricingAuthoritativeEstimate: false,
  warnings: [],
};

export const EMPTY_CART_BOOTSTRAP: CartBootstrapState = {
  status: "EMPTY",
  cart: EMPTY_CART_SNAPSHOT,
  needsCookieClear: false,
};

function toMinorMoney(raw: { amountMinor?: number; currency?: string } | undefined): MinorMoney {
  const minor =
    typeof raw?.amountMinor === "number" && Number.isSafeInteger(raw.amountMinor)
      ? Math.max(0, raw.amountMinor)
      : 0;
  return { amountMinor: minor, currency: "INR" };
}

function adaptSelection(sel: CartSelectionView): CartSelectionModel | null {
  if (!sel.addonId || !sel.type) {
    return null;
  }
  return {
    addonId: sel.addonId,
    code: typeof sel.code === "string" ? sel.code : "",
    type: sel.type,
    label:
      typeof sel.labelSnapshot === "string" ? sel.labelSnapshot : (sel.code ?? "Customization"),
    normalizedValue: typeof sel.normalizedValue === "string" ? sel.normalizedValue : "",
    unitPriceDeltaMinor:
      typeof sel.unitPriceDeltaPaise === "number" && Number.isSafeInteger(sel.unitPriceDeltaPaise)
        ? sel.unitPriceDeltaPaise
        : 0,
    componentVariantId: sel.componentVariantId ?? null,
  };
}

function adaptWarning(w: CartWarningView): CartWarningModel {
  return {
    itemId: w.itemId && w.itemId.length > 0 ? w.itemId : null,
    productId: w.productId ?? null,
    variantId: w.variantId ?? null,
    reasonCode: w.reasonCode ?? "CART_ADVISORY",
    requestedQuantity: typeof w.requestedQuantity === "number" ? w.requestedQuantity : 0,
    retainedQuantity: typeof w.retainedQuantity === "number" ? w.retainedQuantity : 0,
    message: typeof w.message === "string" ? w.message : "Cart item requires review.",
  };
}

function adaptCartItem(item: CartItemResponse): CartItemModel | null {
  if (!item.itemId || !item.variantId || !item.productId) {
    return null;
  }
  const selections = (item.selections ?? [])
    .map(adaptSelection)
    .filter((s): s is CartSelectionModel => s !== null);

  return {
    itemId: item.itemId,
    productId: item.productId,
    productTitle:
      typeof item.productTitle === "string" && item.productTitle.trim().length > 0
        ? item.productTitle
        : "Product",
    productSlug: typeof item.productSlug === "string" ? item.productSlug : "",
    variantId: item.variantId,
    sku: typeof item.sku === "string" ? item.sku : "",
    optionSignature: typeof item.optionSignature === "string" ? item.optionSignature : "",
    quantity:
      typeof item.quantity === "number" && Number.isInteger(item.quantity) ? item.quantity : 0,
    configurationHash: typeof item.configurationHash === "string" ? item.configurationHash : "",
    selections,
    baseUnitPrice: toMinorMoney(item.baseUnitPrice),
    addonUnitDelta: toMinorMoney(item.addonUnitDelta),
    configuredUnitPrice: toMinorMoney(item.configuredUnitPrice),
    lineSubtotal: toMinorMoney(item.lineSubtotal),
    lineDiscount: toMinorMoney(item.lineDiscount),
    estimatedLineTax: toMinorMoney(item.estimatedLineTax),
    estimatedLineTotal: toMinorMoney(item.estimatedLineTotal),
    available: item.available === true,
    availableQuantity:
      typeof item.availableQuantity === "number" && Number.isInteger(item.availableQuantity)
        ? Math.max(0, item.availableQuantity)
        : 0,
    version:
      typeof item.version === "number" && Number.isSafeInteger(item.version) ? item.version : 1,
  };
}

function adaptCouponSummary(raw: CartCouponEvaluationSummary | undefined): CartCouponModel | null {
  if (!raw || !raw.appliedCode) {
    return null;
  }
  return {
    appliedCode: raw.appliedCode,
    eligible: raw.eligible === true,
    discountType: raw.discountType ?? null,
    eligibleBasis: toMinorMoney(raw.eligibleBasis),
    discountAmount: toMinorMoney(raw.discountAmount),
    rejectionReason: raw.rejectionReason ?? null,
  };
}

export function adaptCartResponse(dto: CartResponse): CartSnapshot {
  const items = (dto.items ?? [])
    .map(adaptCartItem)
    .filter((item): item is CartItemModel => item !== null);

  const totalUnits =
    typeof dto.totalUnits === "number" && Number.isInteger(dto.totalUnits) && dto.totalUnits >= 0
      ? dto.totalUnits
      : items.reduce((sum, item) => sum + item.quantity, 0);

  return {
    cartId: dto.cartId ?? null,
    guestCart: dto.guestCart !== false,
    status: typeof dto.status === "string" ? dto.status : items.length > 0 ? "ACTIVE" : "EMPTY",
    version: typeof dto.version === "number" && Number.isSafeInteger(dto.version) ? dto.version : 0,
    expiresAt: dto.expiresAt ?? null,
    appliedCouponCode: dto.appliedCouponCode ?? null,
    coupon: adaptCouponSummary(dto.coupon),
    items,
    totalUnits,
    merchandiseSubtotal: toMinorMoney(dto.merchandiseSubtotal),
    discountTotal: toMinorMoney(dto.discountTotal),
    estimatedTaxTotal: toMinorMoney(dto.estimatedTaxTotal),
    estimatedGrandTotal: toMinorMoney(dto.estimatedGrandTotal),
    gstRegistrationType:
      typeof dto.gstRegistrationType === "string" ? dto.gstRegistrationType : "UNREGISTERED",
    pricingMode: typeof dto.pricingMode === "string" ? dto.pricingMode : "STOREFRONT_PREVIEW",
    pricingAuthoritativeEstimate: dto.pricingAuthoritativeEstimate === true,
    warnings: (dto.warnings ?? []).map(adaptWarning),
  };
}

export function classifyCartStatus(snapshot: CartSnapshot): CartServiceStatus {
  if (snapshot.status === "EMPTY" || (snapshot.items.length === 0 && snapshot.totalUnits === 0)) {
    return "EMPTY";
  }
  return "READY";
}

const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

/**
 * Converts a validated Phase 8D `Phase8ECartHandoff` strictly into `CartDtos.AddCartItemRequest`.
 * Never forwards client-calculated prices, taxes, tenant IDs, or verification hashes.
 */
export function buildAddCartItemPayload(handoff: Phase8ECartHandoff): AddCartItemRequest {
  if (handoff.readiness !== "READY_FOR_CART_INTEGRATION") {
    throw new Error("Product configuration is not ready for cart addition.");
  }
  if (!UUID_RE.test(handoff.variantId)) {
    throw new Error("Selected variant identifier is invalid.");
  }
  const qty = validateItemQuantity(handoff.quantity);
  if (!qty.valid || qty.value === null) {
    throw new Error(qty.error ?? "Selected quantity is invalid.");
  }

  const selections: AddonSelectionInput[] = handoff.selections.map((sel) => {
    if (!UUID_RE.test(sel.addonId)) {
      throw new Error("Selected add-on identifier is invalid.");
    }
    return {
      addonId: sel.addonId,
      inputValue: sel.inputValue,
    };
  });

  return {
    variantId: handoff.variantId,
    quantity: qty.value,
    ...(selections.length > 0 ? { selections } : {}),
  };
}

export function canProceedToCheckout(cart: CartSnapshot | null): {
  readonly allowed: boolean;
  readonly reason: string | null;
} {
  if (!cart || cart.items.length === 0 || cart.status === "EMPTY") {
    return { allowed: false, reason: "Add an item to your shopping bag before checking out." };
  }
  if (cart.items.some((item) => !item.available)) {
    return { allowed: false, reason: "Resolve unavailable items in your bag before checkout." };
  }
  return { allowed: true, reason: null };
}
