import { useRef, useState } from "react";
import { zodResolver } from "@hookform/resolvers/zod";
import { useForm, useWatch } from "react-hook-form";
import { Link } from "react-router";
import { MailCheck, Store } from "lucide-react";
import { Alert, Button, Checkbox, Field, FieldError, FieldLabel, Input } from "@commerceos/ui";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { MERCHANT_PUBLIC_ROUTES } from "../../../app/routing/routes";
import { isMerchantApiError } from "../../../lib/api/errors";
import { AuthLayout } from "../../auth/AuthLayout";
import { PasswordInput } from "../../auth/PasswordInput";
import {
  MERCHANT_PASSWORD_MAX_LENGTH,
  MERCHANT_PASSWORD_MIN_LENGTH,
} from "../../auth/auth-validation";
import {
  createOnboardingIdempotencyKey,
  formatSignupErrorMessage,
  normalizeSubdomainInput,
  previewStorefrontHost,
  selfServiceSignupSchema,
  type SelfServiceSignupFormInput,
} from "../signup-validation";

const SIGNUP_STEPS = [
  "1. Create account",
  "2. Verify email",
  "3. Create store",
  "4. Enroll MFA",
  "5. Launch checklist",
] as const;

export function SignupProgressSteps({ activeStep }: { readonly activeStep: 1 | 2 | 3 }) {
  return (
    <ol
      aria-label="Merchant onboarding steps"
      className="mb-5 flex flex-wrap gap-1.5 text-[11px] font-medium"
    >
      {SIGNUP_STEPS.map((label, idx) => {
        const stepNumber = idx + 1;
        const current = stepNumber === activeStep;
        const complete = stepNumber < activeStep;
        return (
          <li
            key={label}
            aria-current={current ? "step" : undefined}
            className={
              current
                ? "rounded-[4px] border border-accent bg-accent/10 px-2 py-1 text-ink"
                : complete
                  ? "rounded-[4px] border border-border bg-surface-subtle px-2 py-1 text-ink"
                  : "rounded-[4px] border border-border bg-surface px-2 py-1 text-ink-muted"
            }
          >
            {label}
          </li>
        );
      })}
    </ol>
  );
}

export function SignupPage() {
  const { apiClient, csrfManager, config } = useMerchantRuntime();
  const baseDomain = config.platformBaseDomain ?? "commerceos.test";

  const [acceptedMessage, setAcceptedMessage] = useState<string | null>(null);
  const [serverError, setServerError] = useState<{
    readonly title: string;
    readonly message: string;
    readonly uncertainNetwork: boolean;
  } | null>(null);

  // Kept strictly in transient React memory (never localStorage/sessionStorage).
  // Reused across retries of the identical logical submission; rotated whenever any input changes.
  const [idempotencyKey, setIdempotencyKey] = useState<string>(() =>
    createOnboardingIdempotencyKey("ss-signup"),
  );
  const submitInFlightRef = useRef(false);

  const {
    register,
    control,
    handleSubmit,
    setValue,
    setError,
    resetField,
    formState: { errors, isSubmitting },
  } = useForm<SelfServiceSignupFormInput>({
    resolver: zodResolver(selfServiceSignupSchema),
    defaultValues: {
      ownerDisplayName: "",
      email: "",
      password: "",
      storeDisplayName: "",
      subdomain: "",
      termsAccepted: false,
    },
  });

  const watchedSubdomain = useWatch({ control, name: "subdomain" });
  const watchedTerms = useWatch({ control, name: "termsAccepted" });
  const previewHost = previewStorefrontHost(watchedSubdomain ?? "", baseDomain);

  const clearPendingAttemptKey = () => {
    setIdempotencyKey(createOnboardingIdempotencyKey("ss-signup"));
    if (serverError?.uncertainNetwork) {
      setServerError(null);
    }
  };

  const runSignup = async (rawValues: SelfServiceSignupFormInput) => {
    setServerError(null);
    const parsed = selfServiceSignupSchema.safeParse(rawValues);
    if (!parsed.success) {
      submitInFlightRef.current = false;
      return;
    }

    try {
      const csrf = await csrfManager.ensureToken(async () => {
        const res = await apiClient.getCsrfToken();
        return res.csrfToken ?? null;
      });
      const res = await apiClient.submitSelfServiceSignup(
        {
          ownerDisplayName: parsed.data.ownerDisplayName,
          email: parsed.data.email,
          password: parsed.data.password,
          storeDisplayName: parsed.data.storeDisplayName,
          subdomain: parsed.data.subdomain,
          termsAccepted: true,
        },
        idempotencyKey,
        csrf,
      );
      // Clear password from transient form memory immediately after submission.
      resetField("password", { defaultValue: "" });
      setIdempotencyKey(createOnboardingIdempotencyKey("ss-signup"));
      setAcceptedMessage(
        res.message || "If signup is eligible, check your email for verification instructions.",
      );
    } catch (error) {
      if (isMerchantApiError(error)) {
        if (error.kind === "CSRF_INVALID") {
          csrfManager.reset();
        }
        const fieldMap: Record<string, keyof SelfServiceSignupFormInput> = {
          ownerDisplayName: "ownerDisplayName",
          email: "email",
          password: "password",
          storeDisplayName: "storeDisplayName",
          subdomain: "subdomain",
          termsAccepted: "termsAccepted",
        };
        for (const [key, msg] of Object.entries(error.fieldErrors)) {
          const target = fieldMap[key];
          if (target) {
            setError(target, { message: msg });
          }
        }
        if (error.code === "IDEMPOTENCY_CONFLICT") {
          setIdempotencyKey(createOnboardingIdempotencyKey("ss-signup"));
        }
      }
      setServerError(formatSignupErrorMessage(error));
    } finally {
      submitInFlightRef.current = false;
    }
  };

  if (acceptedMessage) {
    return (
      <AuthLayout
        title="Check your email"
        description="Your merchant signup request has been received."
      >
        <div className="space-y-4">
          <SignupProgressSteps activeStep={2} />
          <div className="flex items-start gap-3 rounded-[8px] border border-border bg-surface-subtle p-4">
            <MailCheck className="mt-0.5 h-5 w-5 shrink-0 text-ink" aria-hidden="true" />
            <div className="space-y-1.5 text-sm text-ink">
              <p className="font-semibold">Verification pending</p>
              <p className="text-xs leading-relaxed text-ink-muted" role="status">
                {acceptedMessage}
              </p>
            </div>
          </div>
          <Alert tone="info" title="Security notice">
            Accepting this request does not confirm that an email address is new or verified. Your
            subdomain is reserved only after email verification and store creation complete.
          </Alert>
          <div className="space-y-2.5 pt-1">
            <Button asChild className="min-h-11 w-full">
              <Link to={MERCHANT_PUBLIC_ROUTES.verifyEmail}>Open email verification</Link>
            </Button>
            <Button asChild variant="outline" className="min-h-11 w-full">
              <Link
                to={`${MERCHANT_PUBLIC_ROUTES.login}?next=${encodeURIComponent(MERCHANT_PUBLIC_ROUTES.signupProvision)}`}
              >
                Already verified? Sign in to create your store
              </Link>
            </Button>
          </div>
        </div>
      </AuthLayout>
    );
  }

  return (
    <AuthLayout
      title="Create your merchant store"
      description="Start a self-service CommerceOS merchant account. New workspaces begin unpublished on a 14-day STARTER trial."
      footer={
        <span>
          Already have a merchant account?{" "}
          <Link
            to={MERCHANT_PUBLIC_ROUTES.login}
            className="font-medium text-ink underline underline-offset-4 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
          >
            Sign in
          </Link>
        </span>
      }
    >
      <SignupProgressSteps activeStep={1} />

      <form
        onSubmit={(event) => {
          event.preventDefault();
          if (submitInFlightRef.current) return;
          submitInFlightRef.current = true;
          void handleSubmit(runSignup, () => {
            submitInFlightRef.current = false;
          })(event);
        }}
        onChange={clearPendingAttemptKey}
        noValidate
        className="space-y-4"
      >
        {serverError ? (
          <Alert
            tone={serverError.uncertainNetwork ? "warning" : "danger"}
            title={serverError.title}
          >
            {serverError.message}
          </Alert>
        ) : null}

        <Field
          id="signup-owner-name"
          label="Your full name"
          required
          error={errors.ownerDisplayName?.message}
        >
          <Input
            id="signup-owner-name"
            type="text"
            autoComplete="name"
            maxLength={120}
            invalid={Boolean(errors.ownerDisplayName)}
            className="min-h-11"
            {...register("ownerDisplayName")}
          />
        </Field>

        <Field id="signup-email" label="Work email" required error={errors.email?.message}>
          <Input
            id="signup-email"
            type="email"
            autoComplete="email"
            inputMode="email"
            maxLength={320}
            invalid={Boolean(errors.email)}
            className="min-h-11"
            {...register("email")}
          />
        </Field>

        <div className="flex flex-col gap-1.5">
          <FieldLabel htmlFor="signup-password">
            Password <span aria-hidden="true">*</span>
          </FieldLabel>
          <p id="signup-password-hint" className="text-xs text-ink-muted">
            Use {MERCHANT_PASSWORD_MIN_LENGTH}–{MERCHANT_PASSWORD_MAX_LENGTH} characters. Paste and
            password managers are supported.
          </p>
          <PasswordInput
            id="signup-password"
            autoComplete="new-password"
            invalid={Boolean(errors.password)}
            aria-invalid={Boolean(errors.password)}
            aria-required="true"
            aria-describedby={
              errors.password
                ? "signup-password-hint signup-password-error"
                : "signup-password-hint"
            }
            {...register("password")}
          />
          {errors.password ? (
            <FieldError id="signup-password-error">{errors.password.message}</FieldError>
          ) : null}
        </div>

        <Field
          id="signup-store-name"
          label="Store name"
          required
          error={errors.storeDisplayName?.message}
        >
          <Input
            id="signup-store-name"
            type="text"
            autoComplete="organization"
            maxLength={120}
            invalid={Boolean(errors.storeDisplayName)}
            className="min-h-11"
            {...register("storeDisplayName")}
          />
        </Field>

        <Field
          id="signup-subdomain"
          label="Preferred store subdomain"
          required
          description="Permanent once your store is created. Availability is confirmed after email verification."
          error={errors.subdomain?.message}
        >
          <Input
            id="signup-subdomain"
            type="text"
            autoCapitalize="none"
            autoCorrect="off"
            spellCheck={false}
            maxLength={63}
            placeholder="my-store"
            invalid={Boolean(errors.subdomain)}
            className="min-h-11 font-mono"
            {...register("subdomain", {
              onChange: (event) => {
                const next = normalizeSubdomainInput(event.target.value);
                setValue("subdomain", next, { shouldValidate: false });
              },
            })}
          />
        </Field>

        <div className="flex items-start gap-2.5 rounded-[6px] border border-border bg-surface-subtle px-3 py-2.5 text-xs">
          <Store className="mt-0.5 h-4 w-4 shrink-0 text-ink-muted" aria-hidden="true" />
          <div className="min-w-0">
            <p className="font-medium text-ink">Planned storefront address</p>
            <p className="break-all font-mono text-ink-muted">https://{previewHost}</p>
            <p className="mt-0.5 text-[11px] text-ink-muted">
              Final address is reserved only during verified workspace creation. Starts unpublished.
            </p>
          </div>
        </div>

        <Checkbox
          id="signup-terms"
          checked={Boolean(watchedTerms)}
          onChange={(event) => {
            clearPendingAttemptKey();
            setValue("termsAccepted", event.target.checked, { shouldValidate: true });
          }}
          label="I accept the CommerceOS terms of service and authorize creating a merchant account"
          description="This creates a merchant account, not a platform administrator account."
        />
        {errors.termsAccepted ? (
          <FieldError id="signup-terms-error">{errors.termsAccepted.message}</FieldError>
        ) : null}

        <Button type="submit" className="min-h-11 w-full" loading={isSubmitting}>
          Create merchant account
        </Button>

        <p className="border-t border-border pt-3 text-center text-xs text-ink-muted">
          Already verified and ready to create a store?{" "}
          <Link
            to={MERCHANT_PUBLIC_ROUTES.signupProvision}
            className="font-medium text-ink underline underline-offset-4 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
          >
            Provision workspace
          </Link>
        </p>
      </form>
    </AuthLayout>
  );
}
