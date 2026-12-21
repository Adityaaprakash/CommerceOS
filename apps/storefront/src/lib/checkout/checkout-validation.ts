import type {
  CreateCustomerAddressRequest,
  GuestAddressInput,
  ProblemViolation,
} from "@commerceos/api-client";
import {
  VALID_INDIA_STATE_CODES,
  type CheckoutAddressFormValues,
  type CheckoutContactFormValues,
} from "./checkout-contract";

export type CheckoutFieldName =
  | "recipientName"
  | "email"
  | "phone"
  | "line1"
  | "line2"
  | "city"
  | "stateCode"
  | "postalCode"
  | "country"
  | "couponCode"
  | "addressId"
  | "paymentMethod";

export type CheckoutFieldErrors = Partial<Record<CheckoutFieldName, string>>;

const PIN_RE = /^[1-9][0-9]{5}$/;
const INDIA_MOBILE_RE = /^[6-9][0-9]{9}$/;
const EMAIL_RE = /^[A-Za-z0-9.!#$%&'*+/=?^_`{|}~-]+@[A-Za-z0-9-]+(?:\.[A-Za-z0-9-]+)+$/;
const COUPON_RE = /^[A-Z0-9][A-Z0-9_-]{2,31}$/;

function hasProhibitedControlOrBidi(value: string): boolean {
  for (let i = 0; i < value.length; ) {
    const cp = value.codePointAt(i)!;
    i += cp > 0xffff ? 2 : 1;
    if (
      cp <= 0x1f ||
      (cp >= 0x7f && cp <= 0x9f) ||
      (cp >= 0x202a && cp <= 0x202e) ||
      (cp >= 0x2066 && cp <= 0x2069) ||
      cp === 0x200e ||
      cp === 0x200f ||
      cp === 0x061c ||
      /\p{Cf}/u.test(String.fromCodePoint(cp))
    ) {
      return true;
    }
  }
  return false;
}

function normalizeScalar(
  raw: string,
  label: string,
  maxLength: number,
  required: boolean,
): { readonly value: string | null; readonly error?: string } {
  const trimmed = raw.trim().normalize("NFC");
  if (!trimmed) {
    return required ? { value: null, error: `${label} is required.` } : { value: null };
  }
  if (trimmed.length > maxLength) {
    return { value: null, error: `${label} must not exceed ${maxLength} characters.` };
  }
  if (hasProhibitedControlOrBidi(trimmed)) {
    return { value: null, error: `${label} contains unsupported control characters.` };
  }
  return { value: trimmed };
}

export function normalizeCheckoutPhone(raw: string): {
  readonly value: string | null;
  readonly error?: string;
} {
  const scalar = normalizeScalar(raw, "Mobile number", 24, true);
  if (scalar.error || !scalar.value) {
    return scalar;
  }
  let compact = "";
  for (const ch of scalar.value) {
    if (ch === " " || ch === "-" || ch === "(" || ch === ")") {
      continue;
    }
    compact += ch;
  }
  if (compact.startsWith("+91") && compact.length === 13) {
    compact = compact.slice(3);
  } else if (compact.startsWith("91") && compact.length === 12) {
    compact = compact.slice(2);
  } else if (compact.startsWith("0") && compact.length === 11) {
    compact = compact.slice(1);
  }
  if (!INDIA_MOBILE_RE.test(compact)) {
    return {
      value: null,
      error: "Enter a valid 10-digit Indian mobile number starting with 6-9.",
    };
  }
  return { value: compact };
}

export function normalizeCheckoutEmail(raw: string): {
  readonly value: string | null;
  readonly error?: string;
} {
  const trimmed = raw.trim().normalize("NFC");
  if (!trimmed) {
    return { value: null, error: "Email address is required for order updates." };
  }
  if (trimmed.length > 320 || hasProhibitedControlOrBidi(trimmed)) {
    return { value: null, error: "Enter a valid email address." };
  }
  const lower = trimmed.toLowerCase();
  const atIndex = lower.indexOf("@");
  if (atIndex <= 0 || atIndex > 64 || !EMAIL_RE.test(lower)) {
    return { value: null, error: "Enter a valid email address." };
  }
  return { value: lower };
}

export function validateCheckoutContact(contact: CheckoutContactFormValues): {
  readonly valid: boolean;
  readonly errors: CheckoutFieldErrors;
  readonly normalized: CheckoutContactFormValues | null;
} {
  const errors: CheckoutFieldErrors = {};

  const name = normalizeScalar(contact.recipientName, "Full name", 120, true);
  if (name.error) {
    errors.recipientName = name.error;
  }
  const email = normalizeCheckoutEmail(contact.email);
  if (email.error) {
    errors.email = email.error;
  }
  const phone = normalizeCheckoutPhone(contact.phone);
  if (phone.error) {
    errors.phone = phone.error;
  }

  if (Object.keys(errors).length > 0 || !name.value || !email.value || !phone.value) {
    return { valid: false, errors, normalized: null };
  }
  return {
    valid: true,
    errors: {},
    normalized: {
      recipientName: name.value,
      email: email.value,
      phone: phone.value,
    },
  };
}

export function validateCheckoutAddress(
  contact: CheckoutContactFormValues,
  address: CheckoutAddressFormValues,
): {
  readonly valid: boolean;
  readonly errors: CheckoutFieldErrors;
  readonly guestAddress: GuestAddressInput | null;
  readonly accountAddress: CreateCustomerAddressRequest | null;
} {
  const errors: CheckoutFieldErrors = {};

  const name = normalizeScalar(contact.recipientName, "Recipient name", 120, true);
  if (name.error) {
    errors.recipientName = name.error;
  }
  const phone = normalizeCheckoutPhone(contact.phone);
  if (phone.error) {
    errors.phone = phone.error;
  }
  const line1 = normalizeScalar(address.line1, "Address line 1", 200, true);
  if (line1.error) {
    errors.line1 = line1.error;
  }
  const line2 = normalizeScalar(address.line2, "Address line 2", 200, false);
  if (line2.error) {
    errors.line2 = line2.error;
  }
  const city = normalizeScalar(address.city, "City", 80, true);
  if (city.error) {
    errors.city = city.error;
  }
  const stateScalar = normalizeScalar(address.stateCode, "State / UT", 8, true);
  const stateUpper = stateScalar.value ? stateScalar.value.toUpperCase() : null;
  if (stateScalar.error) {
    errors.stateCode = stateScalar.error;
  } else if (!stateUpper || !VALID_INDIA_STATE_CODES.has(stateUpper)) {
    errors.stateCode = "Select a valid Indian state or Union Territory.";
  }

  const pinScalar = normalizeScalar(address.postalCode, "PIN code", 6, true);
  if (pinScalar.error) {
    errors.postalCode = pinScalar.error;
  } else if (!pinScalar.value || !PIN_RE.test(pinScalar.value)) {
    errors.postalCode = "Enter a valid 6-digit Indian PIN code (e.g. 560001).";
  }

  const countryUpper = (address.country || "IN").trim().toUpperCase();
  if (countryUpper !== "IN") {
    errors.country = "Only India (IN) delivery addresses are currently supported.";
  }

  if (
    Object.keys(errors).length > 0 ||
    !name.value ||
    !phone.value ||
    !line1.value ||
    !city.value ||
    !stateUpper ||
    !pinScalar.value
  ) {
    return { valid: false, errors, guestAddress: null, accountAddress: null };
  }

  const guestAddress: GuestAddressInput = {
    recipientName: name.value,
    phone: phone.value,
    line1: line1.value,
    ...(line2.value ? { line2: line2.value } : {}),
    city: city.value,
    stateCode: stateUpper,
    postalCode: pinScalar.value,
    country: "IN",
  };

  const accountAddress: CreateCustomerAddressRequest = {
    recipientName: name.value,
    phone: phone.value,
    line1: line1.value,
    ...(line2.value ? { line2: line2.value } : {}),
    city: city.value,
    stateCode: stateUpper,
    postalCode: pinScalar.value,
    country: "IN",
    defaultFlag: true,
  };

  return {
    valid: true,
    errors: {},
    guestAddress,
    accountAddress,
  };
}

export function normalizeCouponCodeInput(raw: string): {
  readonly valid: boolean;
  readonly normalizedCode: string | null;
  readonly error?: string;
} {
  const upper = raw.trim().toUpperCase();
  if (!upper) {
    return { valid: false, normalizedCode: null, error: "Enter a coupon code." };
  }
  if (!COUPON_RE.test(upper)) {
    return {
      valid: false,
      normalizedCode: null,
      error: "Coupon codes must be 3-32 characters (A-Z, 0-9, '-' or '_').",
    };
  }
  return { valid: true, normalizedCode: upper };
}

export function validatePinFormat(raw: string): {
  readonly valid: boolean;
  readonly pin: string;
  readonly error?: string;
} {
  const trimmed = raw.trim();
  if (!PIN_RE.test(trimmed)) {
    return {
      valid: false,
      pin: trimmed,
      error: "Enter a valid 6-digit Indian PIN code starting with 1-9.",
    };
  }
  return { valid: true, pin: trimmed };
}

const POINTER_FIELD_MAP: Record<string, CheckoutFieldName> = {
  "/recipientName": "recipientName",
  "/guestAddress/recipientName": "recipientName",
  "/contactEmail": "email",
  "/email": "email",
  "/contactPhone": "phone",
  "/phone": "phone",
  "/guestAddress/phone": "phone",
  "/line1": "line1",
  "/guestAddress/line1": "line1",
  "/line2": "line2",
  "/guestAddress/line2": "line2",
  "/city": "city",
  "/guestAddress/city": "city",
  "/stateCode": "stateCode",
  "/guestAddress/stateCode": "stateCode",
  "/postalCode": "postalCode",
  "/guestAddress/postalCode": "postalCode",
  "/country": "country",
  "/guestAddress/country": "country",
  "/couponCode": "couponCode",
  "/addressId": "addressId",
  "/paymentMethod": "paymentMethod",
};

export function mapViolationsToFieldErrors(
  violations: readonly ProblemViolation[],
): CheckoutFieldErrors {
  const mapped: CheckoutFieldErrors = {};
  for (const v of violations) {
    const field = POINTER_FIELD_MAP[v.pointer];
    if (field && !mapped[field]) {
      mapped[field] = v.message;
    }
  }
  return mapped;
}
