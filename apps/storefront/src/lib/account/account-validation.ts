import type {
  CreateCustomerAddressRequest,
  CustomerAddressResponse,
  CustomerProfileResponse,
  UpdateCustomerAddressRequest,
  UpdateCustomerProfileRequest,
} from "@commerceos/api-client";
import { StorefrontApiError } from "../api/errors";
import {
  mapViolationsToFieldErrors,
  normalizeCheckoutPhone,
  validateCheckoutAddress,
  type CheckoutFieldErrors,
} from "../checkout/checkout-validation";

export interface ProfileFormValues {
  readonly displayName: string;
  readonly phone: string;
  readonly marketingConsent: boolean;
}

export type ProfileFieldErrors = Partial<Record<"displayName" | "phone", string>>;

export interface AccountAddressFormValues {
  readonly recipientName: string;
  readonly phone: string;
  readonly line1: string;
  readonly line2: string;
  readonly city: string;
  readonly stateCode: string;
  readonly postalCode: string;
  readonly country: "IN";
  readonly defaultFlag: boolean;
}

export const EMPTY_ACCOUNT_ADDRESS_VALUES: AccountAddressFormValues = {
  recipientName: "",
  phone: "",
  line1: "",
  line2: "",
  city: "",
  stateCode: "",
  postalCode: "",
  country: "IN",
  defaultFlag: false,
};

export function toProfileFormValues(profile: CustomerProfileResponse): ProfileFormValues {
  return {
    displayName: profile.displayName ?? "",
    phone: profile.phone ?? "",
    marketingConsent: Boolean(profile.marketingConsent),
  };
}

export function toAccountAddressFormValues(
  address: CustomerAddressResponse,
): AccountAddressFormValues {
  return {
    recipientName: address.recipientName ?? "",
    phone: address.phone ?? "",
    line1: address.line1 ?? "",
    line2: address.line2 ?? "",
    city: address.city ?? "",
    stateCode: address.stateCode ?? "",
    postalCode: address.postalCode ?? "",
    country: "IN",
    defaultFlag: Boolean(address.defaultFlag),
  };
}

export function validateProfileForm(
  values: ProfileFormValues,
  currentProfile: CustomerProfileResponse,
): {
  readonly valid: boolean;
  readonly errors: ProfileFieldErrors;
  readonly payload: UpdateCustomerProfileRequest | null;
} {
  const errors: ProfileFieldErrors = {};
  const trimmedName = values.displayName.trim().normalize("NFC");
  if (!trimmedName) {
    errors.displayName = "Display name is required.";
  } else if (trimmedName.length > 120) {
    errors.displayName = "Display name must not exceed 120 characters.";
  }

  const trimmedPhone = values.phone.trim();
  const hadPhone = Boolean(currentProfile.phone && currentProfile.phone.trim().length > 0);
  let normalizedPhone: string | undefined;
  let clearPhone = false;

  if (trimmedPhone.length > 0) {
    const phoneCheck = normalizeCheckoutPhone(trimmedPhone);
    if (phoneCheck.error || !phoneCheck.value) {
      errors.phone = phoneCheck.error ?? "Enter a valid 10-digit Indian mobile number.";
    } else {
      normalizedPhone = phoneCheck.value;
    }
  } else if (hadPhone) {
    clearPhone = true;
  }

  if (Object.keys(errors).length > 0) {
    return { valid: false, errors, payload: null };
  }

  const payload: UpdateCustomerProfileRequest = {
    displayName: trimmedName,
    ...(normalizedPhone !== undefined ? { phone: normalizedPhone } : {}),
    ...(clearPhone ? { clearPhone: true } : {}),
    marketingConsent: values.marketingConsent,
  };
  return { valid: true, errors: {}, payload };
}

export function validateAccountAddressForm(
  values: AccountAddressFormValues,
  existingAddress?: CustomerAddressResponse | null,
): {
  readonly valid: boolean;
  readonly errors: CheckoutFieldErrors;
  readonly createPayload: CreateCustomerAddressRequest | null;
  readonly updatePayload: UpdateCustomerAddressRequest | null;
} {
  const result = validateCheckoutAddress(
    {
      recipientName: values.recipientName,
      email: "account@placeholder.invalid",
      phone: values.phone,
    },
    {
      line1: values.line1,
      line2: values.line2,
      city: values.city,
      stateCode: values.stateCode,
      postalCode: values.postalCode,
      country: values.country || "IN",
    },
  );

  if (!result.valid || !result.guestAddress) {
    return {
      valid: false,
      errors: result.errors,
      createPayload: null,
      updatePayload: null,
    };
  }

  const hadLine2 = Boolean(existingAddress?.line2 && existingAddress.line2.trim().length > 0);
  const hasLine2 = Boolean(
    result.guestAddress.line2 && result.guestAddress.line2.trim().length > 0,
  );

  const createPayload: CreateCustomerAddressRequest = {
    recipientName: result.guestAddress.recipientName,
    phone: result.guestAddress.phone,
    line1: result.guestAddress.line1,
    ...(hasLine2 ? { line2: result.guestAddress.line2 } : {}),
    city: result.guestAddress.city,
    stateCode: result.guestAddress.stateCode,
    postalCode: result.guestAddress.postalCode,
    country: "IN",
    defaultFlag: values.defaultFlag,
  };

  const updatePayload: UpdateCustomerAddressRequest = {
    recipientName: result.guestAddress.recipientName,
    phone: result.guestAddress.phone,
    line1: result.guestAddress.line1,
    ...(hasLine2 ? { line2: result.guestAddress.line2 } : hadLine2 ? { clearLine2: true } : {}),
    city: result.guestAddress.city,
    stateCode: result.guestAddress.stateCode,
    postalCode: result.guestAddress.postalCode,
    country: "IN",
    defaultFlag: values.defaultFlag,
  };

  return {
    valid: true,
    errors: {},
    createPayload,
    updatePayload,
  };
}

export type AccountErrorKind =
  | "SESSION_EXPIRED"
  | "VERSION_CONFLICT"
  | "CSRF_INVALID"
  | "VALIDATION_FAILED"
  | "NOT_FOUND"
  | "FORBIDDEN"
  | "RATE_LIMITED"
  | "UNKNOWN";

export interface ClassifiedAccountError {
  readonly kind: AccountErrorKind;
  readonly message: string;
  readonly fieldErrors: CheckoutFieldErrors & ProfileFieldErrors;
}

export function classifyAccountError(error: unknown): ClassifiedAccountError {
  if (error instanceof StorefrontApiError) {
    if (error.status === 401 || error.code === "AUTHENTICATION_REQUIRED") {
      return {
        kind: "SESSION_EXPIRED",
        message: "Your session has expired. Please sign in again to continue.",
        fieldErrors: {},
      };
    }
    if (error.status === 412 || error.code === "PRECONDITION_FAILED") {
      return {
        kind: "VERSION_CONFLICT",
        message:
          "This record was updated in another session. Reload the latest version before saving again.",
        fieldErrors: {},
      };
    }
    if (error.status === 403 && error.code === "CSRF_INVALID") {
      return {
        kind: "CSRF_INVALID",
        message: "Your security token expired. Please submit your changes again.",
        fieldErrors: {},
      };
    }
    if (error.status === 403) {
      return {
        kind: "FORBIDDEN",
        message: error.detail || "You do not have permission to perform this action.",
        fieldErrors: {},
      };
    }
    if (error.status === 404) {
      return {
        kind: "NOT_FOUND",
        message: error.detail || "The requested record could not be found.",
        fieldErrors: {},
      };
    }
    if (error.status === 429) {
      return {
        kind: "RATE_LIMITED",
        message: error.detail || "Too many requests right now. Please try again shortly.",
        fieldErrors: {},
      };
    }
    if (error.status === 422 || error.category === "VALIDATION") {
      const mapped = mapViolationsToFieldErrors(error.violations);
      const displayNameViolation = error.violations.find((v) => v.pointer === "/displayName");
      return {
        kind: "VALIDATION_FAILED",
        message: error.detail || "Please review the highlighted fields and try again.",
        fieldErrors: {
          ...mapped,
          ...(displayNameViolation ? { displayName: displayNameViolation.message } : {}),
        },
      };
    }
    return {
      kind: "UNKNOWN",
      message: error.detail || "Unable to complete your account request right now.",
      fieldErrors: {},
    };
  }
  return {
    kind: "UNKNOWN",
    message:
      error instanceof Error ? error.message : "Unable to complete your account request right now.",
    fieldErrors: {},
  };
}
