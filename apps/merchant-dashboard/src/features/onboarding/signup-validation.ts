import { z } from "zod";
import {
  MERCHANT_PASSWORD_MAX_LENGTH,
  MERCHANT_PASSWORD_MIN_LENGTH,
  merchantEmailSchema,
} from "../auth/auth-validation";
import { isMerchantApiError, getMerchantErrorMessage } from "../../lib/api/errors";

z.config({ jitless: true });

export const SUBDOMAIN_MIN_LENGTH = 3;
export const SUBDOMAIN_MAX_LENGTH = 63;

const SUBDOMAIN_PATTERN = /^[a-z0-9](?:[a-z0-9-]{1,61}[a-z0-9])$/;

export const PLATFORM_RESERVED_SUBDOMAINS = new Set([
  "www",
  "api",
  "admin",
  "app",
  "auth",
  "mail",
  "noreply",
  "cdn",
  "static",
  "assets",
  "docs",
  "help",
  "support",
  "status",
  "billing",
  "webhooks",
  "internal",
  "platform",
  "shop",
  "store",
  "storefront",
  "checkout",
  "merchant",
  "commerceos",
  "health",
  "oauth",
  "sso",
  "smtp",
  "ftp",
]);

function hasDisallowedDisplayChar(value: string): boolean {
  for (const ch of value) {
    const cp = ch.codePointAt(0) ?? 0;
    if (
      cp <= 0x1f ||
      (cp >= 0x7f && cp <= 0x9f) ||
      (cp >= 0x202a && cp <= 0x202e) ||
      (cp >= 0x2066 && cp <= 0x2069) ||
      cp === 0x200e ||
      cp === 0x200f ||
      cp === 0x061c ||
      /\p{Cf}/u.test(ch)
    ) {
      return true;
    }
  }
  return false;
}

export function normalizeDisplayName(raw: string): string {
  return raw.trim().normalize("NFC");
}

export function normalizeSubdomainInput(raw: string): string {
  return raw.trim().toLowerCase();
}

export function displayNameSchema(label: string) {
  return z
    .string()
    .transform((value) => normalizeDisplayName(value))
    .refine((value) => value.length >= 2, `${label} must be at least 2 characters.`)
    .refine((value) => value.length <= 120, `${label} must be at most 120 characters.`)
    .refine(
      (value) => !hasDisallowedDisplayChar(value),
      `${label} contains prohibited control or bidirectional formatting characters.`,
    );
}

export const merchantSubdomainSchema = z
  .string()
  .transform((value) => normalizeSubdomainInput(value))
  .refine(
    (value) =>
      value.length >= SUBDOMAIN_MIN_LENGTH &&
      value.length <= SUBDOMAIN_MAX_LENGTH &&
      SUBDOMAIN_PATTERN.test(value) &&
      !value.includes("--"),
    "Use 3–63 lowercase letters, numbers, or single hyphens (no leading, trailing, or double hyphens).",
  )
  .refine(
    (value) => !PLATFORM_RESERVED_SUBDOMAINS.has(value),
    "This subdomain is reserved by the platform. Choose a different store address.",
  );

export const selfServiceSignupSchema = z.object({
  ownerDisplayName: displayNameSchema("Your full name"),
  email: merchantEmailSchema,
  password: z
    .string()
    .min(
      MERCHANT_PASSWORD_MIN_LENGTH,
      `Password must be at least ${MERCHANT_PASSWORD_MIN_LENGTH} characters.`,
    )
    .max(
      MERCHANT_PASSWORD_MAX_LENGTH,
      `Password must be at most ${MERCHANT_PASSWORD_MAX_LENGTH} characters.`,
    ),
  storeDisplayName: displayNameSchema("Store name"),
  subdomain: merchantSubdomainSchema,
  termsAccepted: z.boolean().refine((v) => v === true, {
    message: "You must accept the terms of service to create your account.",
  }),
});

export type SelfServiceSignupFormInput = z.input<typeof selfServiceSignupSchema>;
export type SelfServiceSignupValidated = z.output<typeof selfServiceSignupSchema>;

export const COMMON_TIMEZONES = [
  "Asia/Kolkata",
  "UTC",
  "Asia/Dubai",
  "Asia/Singapore",
  "Europe/London",
  "America/New_York",
] as const;

export const selfServiceProvisionSessionSchema = z.object({
  storeDisplayName: displayNameSchema("Store name"),
  subdomain: merchantSubdomainSchema,
  timezone: z
    .string()
    .trim()
    .min(1, "Select a valid timezone.")
    .max(64, "Timezone identifier is too long."),
  termsAccepted: z.boolean().refine((v) => v === true, {
    message: "Confirm the terms of service to provision your workspace.",
  }),
});

export const selfServiceProvisionCredentialsSchema = selfServiceProvisionSessionSchema.extend({
  email: merchantEmailSchema,
  password: z
    .string()
    .min(1, "Enter your account password.")
    .max(MERCHANT_PASSWORD_MAX_LENGTH, "Password is too long."),
});

export type SelfServiceProvisionSessionInput = z.input<typeof selfServiceProvisionSessionSchema>;
export type SelfServiceProvisionCredentialsInput = z.input<
  typeof selfServiceProvisionCredentialsSchema
>;

export function createOnboardingIdempotencyKey(prefix: "ss-signup" | "ss-prov"): string {
  if (typeof crypto !== "undefined" && typeof crypto.randomUUID === "function") {
    return `${prefix}-${crypto.randomUUID()}`;
  }
  return `${prefix}-${Date.now()}-${Math.random().toString(36).slice(2, 12)}`;
}

export function previewStorefrontHost(rawSubdomain: string, baseDomain: string): string {
  const cleaned = normalizeSubdomainInput(rawSubdomain).replace(/[^a-z0-9-]/g, "");
  const slug = cleaned || "your-store";
  return `${slug}.${baseDomain}`;
}

export function formatSignupErrorMessage(error: unknown): {
  readonly title: string;
  readonly message: string;
  readonly uncertainNetwork: boolean;
} {
  if (!isMerchantApiError(error)) {
    return {
      title: "Request could not be completed",
      message: getMerchantErrorMessage(error),
      uncertainNetwork: false,
    };
  }
  if (error.kind === "RATE_LIMITED") {
    const wait =
      error.retryAfterSeconds && error.retryAfterSeconds > 0
        ? ` Please wait ${error.retryAfterSeconds} seconds before trying again.`
        : " Please wait before trying again.";
    return {
      title: "Too many attempts",
      message: `Rate limit reached.${wait}`,
      uncertainNetwork: false,
    };
  }
  if (error.kind === "SERVICE_UNAVAILABLE") {
    return {
      title: "Signup service unavailable",
      message:
        error.code === "AUTH_INFRASTRUCTURE_UNAVAILABLE"
          ? "Account verification email delivery is currently unavailable. No account was created. Please try again later."
          : getMerchantErrorMessage(error),
      uncertainNetwork: false,
    };
  }
  if (error.kind === "NETWORK" || error.kind === "ABORTED") {
    return {
      title: "Connection interrupted",
      message:
        "We could not confirm whether the server completed this request. Retry without editing your details to safely recover using the same request key.",
      uncertainNetwork: true,
    };
  }
  if (error.code === "IDEMPOTENCY_CONFLICT") {
    return {
      title: "Request conflict",
      message:
        "This submission key was already used with different details. Review your entries and submit again.",
      uncertainNetwork: false,
    };
  }
  if (error.kind === "EMAIL_VERIFICATION_REQUIRED") {
    return {
      title: "Email verification required",
      message:
        "Verify your email address first using the link sent to your inbox, then return to create your store.",
      uncertainNetwork: false,
    };
  }
  if (error.kind === "MFA_VERIFICATION_REQUIRED" || error.kind === "MFA_ENROLL_REQUIRED") {
    return {
      title: "Sign in with MFA required",
      message: getMerchantErrorMessage(error),
      uncertainNetwork: false,
    };
  }
  if (error.kind === "CONFLICT") {
    return {
      title: "Subdomain unavailable",
      message: getMerchantErrorMessage(error),
      uncertainNetwork: false,
    };
  }
  return {
    title: "Request could not be completed",
    message: getMerchantErrorMessage(error),
    uncertainNetwork: false,
  };
}
