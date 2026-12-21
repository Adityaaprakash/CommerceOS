import { StorefrontApiError } from "../api/errors";

export const SHOPPER_PASSWORD_MIN_LENGTH = 8;
export const SHOPPER_PASSWORD_MAX_LENGTH = 128;
export const DISPLAY_NAME_MIN_LENGTH = 2;
export const DISPLAY_NAME_MAX_LENGTH = 120;
export const EMAIL_MAX_LENGTH = 320;
export const TOKEN_MIN_LENGTH = 16;
export const TOKEN_MAX_LENGTH = 256;

const BASIC_EMAIL_RE = /^[^\s@]+@[^\s@]+\.[^\s@]+$/;
// Mirrors PasswordService.COMMON_BREACHED_PASSWORDS so client feedback matches backend policy
const COMMON_BREACHED_PASSWORDS = new Set([
  "password",
  "password123",
  "password1234",
  "12345678",
  "123456789",
  "1234567890",
  "123456789012",
  "qwerty123456",
  "letmein12345",
  "admin1234567",
  "welcome12345",
  "commerceos123",
]);

export type AuthFieldErrors = Partial<
  Record<"displayName" | "email" | "password" | "confirmPassword" | "token", string>
>;

export interface ClassifiedAuthError {
  readonly code: string;
  readonly status: number;
  readonly message: string;
  readonly retryAfterSeconds?: number;
  readonly isVerificationRequired: boolean;
  readonly isInvalidToken: boolean;
  readonly isRateLimited: boolean;
  readonly fieldErrors: AuthFieldErrors;
}

export function normalizeEmailInput(rawEmail: string): string {
  return rawEmail.trim().toLowerCase();
}

export function validateEmailField(rawEmail: string): string | null {
  const normalized = normalizeEmailInput(rawEmail);
  if (!normalized) {
    return "Email address is required.";
  }
  if (normalized.length > EMAIL_MAX_LENGTH || !BASIC_EMAIL_RE.test(normalized)) {
    return "Enter a valid email address.";
  }
  return null;
}

export function validateDisplayNameField(rawName: string): string | null {
  const trimmed = rawName.normalize("NFC").trim();
  if (trimmed.length < DISPLAY_NAME_MIN_LENGTH || trimmed.length > DISPLAY_NAME_MAX_LENGTH) {
    return `Full name must be between ${DISPLAY_NAME_MIN_LENGTH} and ${DISPLAY_NAME_MAX_LENGTH} characters.`;
  }
  return null;
}

/**
 * Validates a login password without trimming, transforming, or blocking pasted passphrases.
 */
export function validateLoginPasswordField(rawPassword: string): string | null {
  if (!rawPassword || rawPassword.length === 0) {
    return "Password is required.";
  }
  if (rawPassword.length > SHOPPER_PASSWORD_MAX_LENGTH) {
    return `Password must not exceed ${SHOPPER_PASSWORD_MAX_LENGTH} characters.`;
  }
  if (rawPassword.includes("\0")) {
    return "Password contains unsupported control characters.";
  }
  return null;
}

/**
 * Mirrors backend `PasswordService.validateNewPassword` for `AuthAudience.SHOPPER`
 * without altering user input or restricting paste/password-manager passphrases.
 */
export function validateNewShopperPasswordField(
  rawPassword: string,
  rawEmail?: string,
): string | null {
  if (!rawPassword || rawPassword.trim().length === 0) {
    return "Password is required.";
  }
  if (rawPassword.includes("\0")) {
    return "Password contains unsupported control characters.";
  }
  if (
    rawPassword.length < SHOPPER_PASSWORD_MIN_LENGTH ||
    rawPassword.length > SHOPPER_PASSWORD_MAX_LENGTH
  ) {
    return `Password must be between ${SHOPPER_PASSWORD_MIN_LENGTH} and ${SHOPPER_PASSWORD_MAX_LENGTH} characters.`;
  }
  const lowered = rawPassword.toLowerCase();
  if (COMMON_BREACHED_PASSWORDS.has(lowered)) {
    return "Choose a stronger password that is not on common breached-password lists.";
  }
  const normalizedEmail = rawEmail ? normalizeEmailInput(rawEmail) : "";
  if (normalizedEmail && lowered === normalizedEmail) {
    return "Password must not be the same as your email address.";
  }
  return null;
}

export function validateConfirmPasswordField(
  password: string,
  confirmPassword: string,
): string | null {
  if (!confirmPassword) {
    return "Confirm your password.";
  }
  if (password !== confirmPassword) {
    return "Passwords do not match.";
  }
  return null;
}

export function validateOneTimeToken(rawToken: string): string | null {
  const trimmed = rawToken.trim();
  if (trimmed.length < TOKEN_MIN_LENGTH || trimmed.length > TOKEN_MAX_LENGTH) {
    return "This link is incomplete or invalid.";
  }
  return null;
}

export function validateLoginForm(email: string, password: string): AuthFieldErrors {
  const errors: AuthFieldErrors = {};
  const emailErr = validateEmailField(email);
  if (emailErr) errors.email = emailErr;
  const passErr = validateLoginPasswordField(password);
  if (passErr) errors.password = passErr;
  return errors;
}

export function validateRegisterForm(
  displayName: string,
  email: string,
  password: string,
  confirmPassword: string,
): AuthFieldErrors {
  const errors: AuthFieldErrors = {};
  const nameErr = validateDisplayNameField(displayName);
  if (nameErr) errors.displayName = nameErr;
  const emailErr = validateEmailField(email);
  if (emailErr) errors.email = emailErr;
  const passErr = validateNewShopperPasswordField(password, email);
  if (passErr) errors.password = passErr;
  const confirmErr = validateConfirmPasswordField(password, confirmPassword);
  if (confirmErr) errors.confirmPassword = confirmErr;
  return errors;
}

export function validateResetPasswordForm(
  token: string,
  newPassword: string,
  confirmPassword: string,
): AuthFieldErrors {
  const errors: AuthFieldErrors = {};
  const tokenErr = validateOneTimeToken(token);
  if (tokenErr) errors.token = tokenErr;
  const passErr = validateNewShopperPasswordField(newPassword);
  if (passErr) errors.password = passErr;
  const confirmErr = validateConfirmPasswordField(newPassword, confirmPassword);
  if (confirmErr) errors.confirmPassword = confirmErr;
  return errors;
}

export function requireCsrfToken(token: string | undefined): string {
  if (!token || token.trim().length === 0) {
    throw new StorefrontApiError({
      status: 403,
      code: "CSRF_INVALID",
      title: "Security token unavailable",
      detail: "Your security token could not be verified. Please try again.",
      violations: [],
      retryable: false,
    });
  }
  return token;
}

export function classifyAuthError(error: unknown): ClassifiedAuthError {
  if (error instanceof StorefrontApiError) {
    const fieldErrors: AuthFieldErrors = {};
    for (const v of error.violations) {
      if (v.pointer === "/displayName" && !fieldErrors.displayName) {
        fieldErrors.displayName = v.message;
      } else if (v.pointer === "/email" && !fieldErrors.email) {
        fieldErrors.email = v.message;
      } else if (
        (v.pointer === "/password" || v.pointer === "/newPassword") &&
        !fieldErrors.password
      ) {
        fieldErrors.password = v.message;
      } else if (v.pointer === "/token" && !fieldErrors.token) {
        fieldErrors.token = v.message;
      }
    }

    if (error.code === "INVALID_CREDENTIALS" || error.status === 401) {
      return {
        code: error.code,
        status: error.status,
        message: "Invalid email or password.",
        isVerificationRequired: false,
        isInvalidToken: false,
        isRateLimited: false,
        fieldErrors,
      };
    }

    if (error.code === "EMAIL_VERIFICATION_REQUIRED") {
      return {
        code: error.code,
        status: error.status,
        message: "Verify your email address before signing in.",
        isVerificationRequired: true,
        isInvalidToken: false,
        isRateLimited: false,
        fieldErrors,
      };
    }

    if (error.code === "INVALID_OR_EXPIRED_TOKEN") {
      return {
        code: error.code,
        status: error.status,
        message: "This link is invalid, expired, or has already been used.",
        isVerificationRequired: false,
        isInvalidToken: true,
        isRateLimited: false,
        fieldErrors,
      };
    }

    if (error.status === 429) {
      const retryNote =
        error.retryAfterSeconds !== undefined
          ? ` Please wait about ${error.retryAfterSeconds} seconds and try again.`
          : " Please wait a moment and try again.";
      return {
        code: error.code,
        status: 429,
        message: `Too many attempts.${retryNote}`,
        retryAfterSeconds: error.retryAfterSeconds,
        isVerificationRequired: false,
        isInvalidToken: false,
        isRateLimited: true,
        fieldErrors,
      };
    }

    if (error.status === 403 && error.code === "CSRF_INVALID") {
      return {
        code: error.code,
        status: 403,
        message: "Your security token expired. Please submit the form again.",
        isVerificationRequired: false,
        isInvalidToken: false,
        isRateLimited: false,
        fieldErrors,
      };
    }

    if (error.status === 422 || error.status === 400) {
      return {
        code: error.code,
        status: error.status,
        message: error.detail || "Please review the highlighted fields and try again.",
        isVerificationRequired: false,
        isInvalidToken: false,
        isRateLimited: false,
        fieldErrors,
      };
    }

    if (error.status >= 500 || error.status === 0) {
      return {
        code: error.code,
        status: error.status,
        message: "Account service is temporarily unavailable. Please try again shortly.",
        isVerificationRequired: false,
        isInvalidToken: false,
        isRateLimited: false,
        fieldErrors,
      };
    }

    return {
      code: error.code,
      status: error.status,
      message: error.detail || "Unable to complete request. Please try again.",
      isVerificationRequired: false,
      isInvalidToken: false,
      isRateLimited: false,
      fieldErrors,
    };
  }

  return {
    code: "NETWORK_ERROR",
    status: 0,
    message: "Unable to reach the server. Check your connection and try again.",
    isVerificationRequired: false,
    isInvalidToken: false,
    isRateLimited: false,
    fieldErrors: {},
  };
}
