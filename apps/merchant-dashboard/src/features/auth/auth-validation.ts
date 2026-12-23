import { z } from "zod";

z.config({ jitless: true });

export const MERCHANT_PASSWORD_MIN_LENGTH = 12;
export const MERCHANT_PASSWORD_MAX_LENGTH = 128;

export const merchantEmailSchema = z
  .string()
  .trim()
  .min(3, "Enter a valid email address.")
  .max(320, "Email address is too long.")
  .email("Enter a valid email address.");

export const merchantLoginSchema = z.object({
  email: merchantEmailSchema,
  password: z
    .string()
    .min(1, "Enter your password.")
    .max(MERCHANT_PASSWORD_MAX_LENGTH, "Password is too long."),
});

export type MerchantLoginInput = z.infer<typeof merchantLoginSchema>;

export const merchantEmailActionSchema = z.object({
  email: merchantEmailSchema,
});

export type MerchantEmailActionInput = z.infer<typeof merchantEmailActionSchema>;

export const merchantResetPasswordSchema = z
  .object({
    newPassword: z
      .string()
      .min(
        MERCHANT_PASSWORD_MIN_LENGTH,
        `Password must be at least ${MERCHANT_PASSWORD_MIN_LENGTH} characters.`,
      )
      .max(
        MERCHANT_PASSWORD_MAX_LENGTH,
        `Password must be at most ${MERCHANT_PASSWORD_MAX_LENGTH} characters.`,
      ),
    confirmPassword: z.string().min(1, "Confirm your new password."),
  })
  .refine((data) => data.newPassword === data.confirmPassword, {
    path: ["confirmPassword"],
    message: "Passwords do not match.",
  });

export type MerchantResetPasswordInput = z.infer<typeof merchantResetPasswordSchema>;

export const merchantTotpCodeSchema = z.object({
  code: z
    .string()
    .trim()
    .regex(/^[0-9]{6}$/, "Enter the 6-digit authenticator code."),
});

export type MerchantTotpCodeInput = z.infer<typeof merchantTotpCodeSchema>;

export const merchantRecoveryCodeSchema = z.object({
  recoveryCode: z
    .string()
    .trim()
    .min(8, "Enter a valid recovery code.")
    .max(64, "Recovery code is too long."),
});

export type MerchantRecoveryCodeInput = z.infer<typeof merchantRecoveryCodeSchema>;

function hasControlCharacter(value: string): boolean {
  for (let i = 0; i < value.length; i += 1) {
    const code = value.charCodeAt(i);
    if (code <= 0x1f || code === 0x7f) {
      return true;
    }
  }
  return false;
}

export function sanitizeReturnPath(raw: string | null | undefined, fallback = "/"): string {
  if (!raw || typeof raw !== "string") {
    return fallback;
  }
  const trimmed = raw.trim();
  if (
    trimmed.length === 0 ||
    !trimmed.startsWith("/") ||
    trimmed.startsWith("//") ||
    trimmed.includes("\\") ||
    hasControlCharacter(trimmed) ||
    /^[a-zA-Z][a-zA-Z0-9+.-]*:/.test(trimmed)
  ) {
    return fallback;
  }
  if (trimmed === "/auth" || trimmed.startsWith("/auth/") || trimmed.startsWith("/auth?")) {
    return fallback;
  }
  return trimmed;
}

export function buildLoginRedirectUrl(pathname: string, search = "", reason?: "expired"): string {
  const safeNext = sanitizeReturnPath(`${pathname}${search}`, "/");
  const params = new URLSearchParams();
  if (safeNext !== "/") {
    params.set("next", safeNext);
  }
  if (reason === "expired") {
    params.set("reason", "expired");
  }
  const qs = params.toString();
  return qs ? `/auth/login?${qs}` : "/auth/login";
}
