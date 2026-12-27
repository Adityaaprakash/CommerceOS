import type {
  PaymentConnectionStatus,
  PaymentConnectionValidationStatus,
  PaymentMode,
} from "@commerceos/api-client";

const ACCOUNT_ID_PATTERN = /^[A-Za-z0-9_-]{4,128}$/;
const RZP_TEST_KEY_PATTERN = /^rzp_test_[A-Za-z0-9]{6,55}$/;
const RZP_LIVE_KEY_PATTERN = /^rzp_live_[A-Za-z0-9]{6,55}$/;

export function containsMaskedPlaceholder(raw: string): boolean {
  const upper = raw.toUpperCase();
  return raw.includes("****") || upper.includes("REDACTED") || raw.includes("••");
}

export function hasControlCharacters(raw: string): boolean {
  for (let i = 0; i < raw.length; i += 1) {
    const code = raw.charCodeAt(i);
    if (code <= 0x1f || (code >= 0x7f && code <= 0x9f)) {
      return true;
    }
  }
  return false;
}

export interface PaymentConnectionFormState {
  readonly externalAccountId: string;
  readonly keyId: string;
  readonly keySecret: string;
  readonly webhookSecret: string;
  readonly acknowledgeLiveRisk: boolean;
}

export function validatePaymentConnectionForm(
  form: PaymentConnectionFormState,
  mode: PaymentMode,
): Record<string, string> {
  const errors: Record<string, string> = {};

  const account = form.externalAccountId.trim();
  if (!ACCOUNT_ID_PATTERN.test(account) || hasControlCharacters(account)) {
    errors.externalAccountId =
      "Use 4 to 128 letters, digits, hyphens (-), or underscores (_), with no spaces.";
  }

  const keyId = form.keyId.trim();
  if (!keyId) {
    errors.keyId = "Razorpay Key ID is required.";
  } else if (containsMaskedPlaceholder(keyId)) {
    errors.keyId = "Enter a real Key ID rather than a masked placeholder.";
  } else {
    const expected = mode === "TEST" ? RZP_TEST_KEY_PATTERN : RZP_LIVE_KEY_PATTERN;
    const prefix = mode === "TEST" ? "rzp_test_" : "rzp_live_";
    if (!expected.test(keyId)) {
      errors.keyId = `Razorpay ${mode} mode requires a Key ID starting with ${prefix} followed by 6 to 55 alphanumeric characters.`;
    }
  }

  const keySecret = form.keySecret.trim();
  if (!keySecret) {
    errors.keySecret = "Razorpay Key Secret is required.";
  } else if (containsMaskedPlaceholder(keySecret)) {
    errors.keySecret = "Enter a real Key Secret rather than a masked placeholder.";
  } else if (keySecret.length < 12 || keySecret.length > 128 || hasControlCharacters(keySecret)) {
    errors.keySecret = "Key Secret must be 12 to 128 characters with no control characters.";
  }

  const webhookSecret = form.webhookSecret.trim();
  if (webhookSecret) {
    if (containsMaskedPlaceholder(webhookSecret)) {
      errors.webhookSecret = "Enter a real webhook secret or leave blank to keep existing.";
    } else if (
      webhookSecret.length < 12 ||
      webhookSecret.length > 128 ||
      hasControlCharacters(webhookSecret)
    ) {
      errors.webhookSecret =
        "Webhook secret must be 12 to 128 characters when supplied (or leave blank to keep existing).";
    }
  }

  if (mode === "LIVE" && !form.acknowledgeLiveRisk) {
    errors.acknowledgeLiveRisk =
      "Confirm you understand LIVE credentials affect real customer checkouts.";
  }

  return errors;
}

export function formatPaymentModeLabel(mode: PaymentMode): string {
  return mode === "LIVE" ? "LIVE — Production" : "TEST — Sandbox";
}

export function formatConnectionStatusLabel(status: PaymentConnectionStatus | undefined): string {
  switch (status) {
    case "ACTIVE":
      return "Active";
    case "DISABLED":
      return "Disabled";
    default:
      return "Not configured";
  }
}

export function formatValidationStatusLabel(
  status: PaymentConnectionValidationStatus | undefined,
): string {
  switch (status) {
    case "VERIFIED":
      return "Verified";
    case "INVALID":
      return "Invalid";
    case "UNVERIFIED":
      return "Unverified";
    default:
      return "Not tested";
  }
}

export function formatPaymentTimestampIst(iso: string | undefined): string {
  if (!iso) {
    return "Never";
  }
  const parsed = new Date(iso);
  if (Number.isNaN(parsed.getTime())) {
    return iso;
  }
  return `${new Intl.DateTimeFormat("en-IN", {
    timeZone: "Asia/Kolkata",
    day: "2-digit",
    month: "short",
    year: "numeric",
    hour: "2-digit",
    minute: "2-digit",
    hour12: false,
  }).format(parsed)} IST`;
}
