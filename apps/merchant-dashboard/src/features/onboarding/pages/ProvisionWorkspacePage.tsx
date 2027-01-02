import { useRef, useState } from "react";
import { zodResolver } from "@hookform/resolvers/zod";
import { useForm, useWatch } from "react-hook-form";
import { Link, Navigate, useNavigate } from "react-router";
import { ShieldCheck, Store } from "lucide-react";
import type { SelfServiceProvisionResponse } from "@commerceos/api-client";
import {
  Alert,
  Button,
  Checkbox,
  Field,
  FieldError,
  FieldLabel,
  Input,
  LoadingIndicator,
  Select,
} from "@commerceos/ui";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { MERCHANT_PUBLIC_ROUTES } from "../../../app/routing/routes";
import { isMerchantApiError } from "../../../lib/api/errors";
import { AuthLayout } from "../../auth/AuthLayout";
import { useMerchantAuth } from "../../auth/MerchantAuthContext";
import { PasswordInput } from "../../auth/PasswordInput";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import {
  COMMON_TIMEZONES,
  createOnboardingIdempotencyKey,
  formatSignupErrorMessage,
  normalizeSubdomainInput,
  previewStorefrontHost,
  selfServiceProvisionCredentialsSchema,
  selfServiceProvisionSessionSchema,
  type SelfServiceProvisionCredentialsInput,
} from "../signup-validation";
import { SignupProgressSteps } from "./SignupPage";

export function ProvisionWorkspacePage() {
  const { status: authStatus } = useMerchantAuth();
  const [useCredentialsMode, setUseCredentialsMode] = useState(false);
  const [provisioned, setProvisioned] = useState<SelfServiceProvisionResponse | null>(null);

  if (authStatus === "initializing") {
    return (
      <AuthLayout title="Checking session" description="Verifying your merchant access securely.">
        <div className="flex justify-center py-6">
          <LoadingIndicator label="Verifying merchant session…" />
        </div>
      </AuthLayout>
    );
  }
  if (authStatus === "challenge_required") {
    return <Navigate to={MERCHANT_PUBLIC_ROUTES.challenge} replace />;
  }
  if (authStatus === "mfa_enrollment_required") {
    return (
      <Navigate
        to={`${MERCHANT_PUBLIC_ROUTES.mfaEnroll}?next=${encodeURIComponent("/onboarding")}`}
        replace
      />
    );
  }

  const isSessionAuthenticated = authStatus === "authenticated";

  if (provisioned) {
    const nextHref = provisioned.mfaEnrollmentRequired
      ? `${MERCHANT_PUBLIC_ROUTES.mfaEnroll}?next=${encodeURIComponent("/onboarding")}`
      : "/onboarding";
    return (
      <AuthLayout
        title={provisioned.idempotentReplay ? "Workspace already created" : "Workspace created"}
        description="Your store workspace is ready for setup and remains unpublished."
      >
        <div className="space-y-4">
          <SignupProgressSteps activeStep={3} />
          <Alert
            tone="success"
            title={
              provisioned.idempotentReplay
                ? "Recovered existing workspace"
                : "Provisioning complete"
            }
          >
            <p>
              Store host{" "}
              <span className="break-all font-mono font-semibold">{provisioned.primaryHost}</span>{" "}
              is reserved permanently for your workspace.
            </p>
          </Alert>
          <dl className="grid grid-cols-1 gap-2 rounded-[6px] border border-border bg-surface-subtle p-3.5 text-xs sm:grid-cols-2">
            <div>
              <dt className="text-ink-muted">Storefront address</dt>
              <dd className="break-all font-mono text-ink">{provisioned.primaryHost}</dd>
            </div>
            <div>
              <dt className="text-ink-muted">Publication state</dt>
              <dd className="font-medium text-ink">
                {provisioned.storefrontPublished ? "Published" : "Unpublished (draft setup)"}
              </dd>
            </div>
            <div>
              <dt className="text-ink-muted">Assigned role</dt>
              <dd className="font-medium text-ink">{provisioned.ownerRole}</dd>
            </div>
            <div>
              <dt className="text-ink-muted">MFA requirement</dt>
              <dd className="font-medium text-ink">
                {provisioned.mfaEnrollmentRequired ? "Enrollment required" : "Verified"}
              </dd>
            </div>
          </dl>
          <div className="flex items-start gap-2 rounded-[6px] border border-border bg-surface-subtle p-3 text-xs text-ink-muted">
            <ShieldCheck className="mt-0.5 h-4 w-4 shrink-0 text-ink" aria-hidden="true" />
            <span>
              Your store starts on a 14-day STARTER trial with zero billing charges. Plan quotas and
              feature entitlements are actively enforced against your STARTER trial limits.
            </span>
          </div>
          {isSessionAuthenticated ? (
            <Button asChild className="min-h-11 w-full">
              <Link to={nextHref}>
                {provisioned.mfaEnrollmentRequired
                  ? "Set up required MFA"
                  : "Open onboarding checklist"}
              </Link>
            </Button>
          ) : (
            <Button asChild className="min-h-11 w-full">
              <Link
                to={`${MERCHANT_PUBLIC_ROUTES.login}?next=${encodeURIComponent("/onboarding")}`}
              >
                Sign in to enroll MFA & open onboarding
              </Link>
            </Button>
          )}
        </div>
      </AuthLayout>
    );
  }

  const showForm = isSessionAuthenticated || useCredentialsMode;

  return (
    <AuthLayout
      title="Create your store workspace"
      description="Reserve your permanent platform subdomain and initialize an unpublished workspace."
      footer={
        <span>
          Need to start signup or verify email?{" "}
          <Link
            to={MERCHANT_PUBLIC_ROUTES.signup}
            className="font-medium text-ink underline underline-offset-4 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
          >
            Back to signup
          </Link>
        </span>
      }
    >
      <SignupProgressSteps activeStep={3} />

      {!showForm ? (
        <div className="space-y-4">
          <Alert tone="info" title="Sign in recommended">
            Sign in with your verified merchant account to reserve your permanent subdomain without
            re-entering your password here.
          </Alert>
          <Button asChild className="min-h-11 w-full">
            <Link
              to={`${MERCHANT_PUBLIC_ROUTES.login}?next=${encodeURIComponent(MERCHANT_PUBLIC_ROUTES.signupProvision)}`}
            >
              Sign in to create your store
            </Link>
          </Button>
          <Button
            type="button"
            variant="outline"
            className="min-h-11 w-full"
            onClick={() => setUseCredentialsMode(true)}
          >
            Continue with verified email & password
          </Button>
          <p className="text-center text-[11px] text-ink-muted">
            Accounts with MFA already enabled must sign in with MFA first.
          </p>
        </div>
      ) : (
        <ProvisionWorkspaceForm
          key={isSessionAuthenticated ? "session" : "credentials"}
          isSessionAuthenticated={isSessionAuthenticated}
          onProvisioned={setProvisioned}
        />
      )}
    </AuthLayout>
  );
}

function ProvisionWorkspaceForm({
  isSessionAuthenticated,
  onProvisioned,
}: {
  readonly isSessionAuthenticated: boolean;
  readonly onProvisioned: (res: SelfServiceProvisionResponse) => void;
}) {
  const { apiClient, csrfManager, config } = useMerchantRuntime();
  const { identity, refreshSession } = useMerchantAuth();
  const { refreshWorkspaces } = useMerchantWorkspace();
  const navigate = useNavigate();

  const baseDomain = config.platformBaseDomain ?? "commerceos.test";
  const [idempotencyKey, setIdempotencyKey] = useState<string>(() =>
    createOnboardingIdempotencyKey("ss-prov"),
  );
  const submitInFlightRef = useRef(false);
  const [serverError, setServerError] = useState<{
    readonly title: string;
    readonly message: string;
    readonly uncertainNetwork: boolean;
  } | null>(null);

  const form = useForm<SelfServiceProvisionCredentialsInput>({
    resolver: zodResolver(
      (isSessionAuthenticated
        ? selfServiceProvisionSessionSchema
        : selfServiceProvisionCredentialsSchema) as typeof selfServiceProvisionCredentialsSchema,
    ),
    defaultValues: {
      email: "",
      password: "",
      storeDisplayName: "",
      subdomain: "",
      timezone: "Asia/Kolkata",
      termsAccepted: false,
    },
  });

  const watchedSubdomain = useWatch({ control: form.control, name: "subdomain" });
  const watchedTerms = useWatch({ control: form.control, name: "termsAccepted" });
  const previewHost = previewStorefrontHost(watchedSubdomain ?? "", baseDomain);

  const clearAttemptKeyOnEdit = () => {
    setIdempotencyKey(createOnboardingIdempotencyKey("ss-prov"));
    if (serverError?.uncertainNetwork) {
      setServerError(null);
    }
  };

  const runProvision = async (rawValues: SelfServiceProvisionCredentialsInput) => {
    setServerError(null);

    let payload: {
      email?: string;
      password?: string;
      storeDisplayName: string;
      subdomain: string;
      timezone: string;
      termsAccepted: true;
    };
    if (isSessionAuthenticated) {
      const parsed = selfServiceProvisionSessionSchema.safeParse(rawValues);
      if (!parsed.success) {
        submitInFlightRef.current = false;
        return;
      }
      payload = {
        storeDisplayName: parsed.data.storeDisplayName,
        subdomain: parsed.data.subdomain,
        timezone: parsed.data.timezone,
        termsAccepted: true,
      };
    } else {
      const parsed = selfServiceProvisionCredentialsSchema.safeParse(rawValues);
      if (!parsed.success) {
        submitInFlightRef.current = false;
        return;
      }
      payload = {
        email: parsed.data.email,
        password: parsed.data.password,
        storeDisplayName: parsed.data.storeDisplayName,
        subdomain: parsed.data.subdomain,
        timezone: parsed.data.timezone,
        termsAccepted: true,
      };
    }

    try {
      const csrf = await csrfManager.ensureToken(async () => {
        const res = await apiClient.getCsrfToken();
        return res.csrfToken ?? null;
      });
      const res = await apiClient.provisionSelfServiceWorkspace(payload, idempotencyKey, csrf);
      form.resetField("password", { defaultValue: "" });
      setIdempotencyKey(createOnboardingIdempotencyKey("ss-prov"));
      onProvisioned(res);

      // Reconcile dynamic OWNER MFA policy immediately after workspace creation.
      if (isSessionAuthenticated) {
        await refreshSession();
        if (res.mfaEnrollmentRequired) {
          navigate(
            `${MERCHANT_PUBLIC_ROUTES.mfaEnroll}?next=${encodeURIComponent("/onboarding")}`,
            { replace: true },
          );
          return;
        }
        await refreshWorkspaces();
      }
    } catch (error) {
      if (isMerchantApiError(error)) {
        if (error.kind === "CSRF_INVALID") {
          csrfManager.reset();
        }
        if (error.code === "IDEMPOTENCY_CONFLICT") {
          setIdempotencyKey(createOnboardingIdempotencyKey("ss-prov"));
        }
        const fieldMap: Record<string, keyof SelfServiceProvisionCredentialsInput> = {
          email: "email",
          password: "password",
          storeDisplayName: "storeDisplayName",
          subdomain: "subdomain",
          timezone: "timezone",
          termsAccepted: "termsAccepted",
        };
        for (const [key, msg] of Object.entries(error.fieldErrors)) {
          const target = fieldMap[key];
          if (target) {
            form.setError(target, { message: msg });
          }
        }
      }
      setServerError(formatSignupErrorMessage(error));
    } finally {
      submitInFlightRef.current = false;
    }
  };

  return (
    <form
      onSubmit={(event) => {
        event.preventDefault();
        if (submitInFlightRef.current) return;
        submitInFlightRef.current = true;
        void form.handleSubmit(runProvision, () => {
          submitInFlightRef.current = false;
        })(event);
      }}
      onChange={clearAttemptKeyOnEdit}
      noValidate
      className="space-y-4"
    >
      {isSessionAuthenticated && identity?.emailMasked ? (
        <div className="rounded-[6px] border border-border bg-surface-subtle px-3 py-2 text-xs text-ink-muted">
          Signed in as <span className="font-medium text-ink">{identity.emailMasked}</span>
        </div>
      ) : null}

      {serverError ? (
        <Alert tone={serverError.uncertainNetwork ? "warning" : "danger"} title={serverError.title}>
          {serverError.message}
        </Alert>
      ) : null}

      {!isSessionAuthenticated ? (
        <>
          <Field
            id="provision-email"
            label="Verified merchant email"
            required
            error={form.formState.errors.email?.message}
          >
            <Input
              id="provision-email"
              type="email"
              autoComplete="username"
              inputMode="email"
              invalid={Boolean(form.formState.errors.email)}
              className="min-h-11"
              {...form.register("email")}
            />
          </Field>

          <div className="flex flex-col gap-1.5">
            <FieldLabel htmlFor="provision-password">
              Account password <span aria-hidden="true">*</span>
            </FieldLabel>
            <PasswordInput
              id="provision-password"
              autoComplete="current-password"
              invalid={Boolean(form.formState.errors.password)}
              aria-invalid={Boolean(form.formState.errors.password)}
              aria-required="true"
              aria-describedby={
                form.formState.errors.password ? "provision-password-error" : undefined
              }
              {...form.register("password")}
            />
            {form.formState.errors.password ? (
              <FieldError id="provision-password-error">
                {form.formState.errors.password.message}
              </FieldError>
            ) : null}
          </div>
        </>
      ) : null}

      <Field
        id="provision-store-name"
        label="Store name"
        required
        error={form.formState.errors.storeDisplayName?.message}
      >
        <Input
          id="provision-store-name"
          type="text"
          autoComplete="organization"
          maxLength={120}
          invalid={Boolean(form.formState.errors.storeDisplayName)}
          className="min-h-11"
          {...form.register("storeDisplayName")}
        />
      </Field>

      <Field
        id="provision-subdomain"
        label="Permanent platform subdomain"
        required
        description="Cannot be changed or reassigned to another store after creation, even if archived."
        error={form.formState.errors.subdomain?.message}
      >
        <Input
          id="provision-subdomain"
          type="text"
          autoCapitalize="none"
          autoCorrect="off"
          spellCheck={false}
          maxLength={63}
          placeholder="my-store"
          invalid={Boolean(form.formState.errors.subdomain)}
          className="min-h-11 font-mono"
          {...form.register("subdomain", {
            onChange: (event) => {
              const next = normalizeSubdomainInput(event.target.value);
              form.setValue("subdomain", next, { shouldValidate: false });
            },
          })}
        />
      </Field>

      <div className="flex items-start gap-2.5 rounded-[6px] border border-border bg-surface-subtle px-3 py-2.5 text-xs">
        <Store className="mt-0.5 h-4 w-4 shrink-0 text-ink-muted" aria-hidden="true" />
        <div className="min-w-0">
          <p className="font-medium text-ink">Storefront host preview</p>
          <p className="break-all font-mono text-ink-muted">https://{previewHost}</p>
          <p className="mt-0.5 text-[11px] text-ink-muted">
            Availability is verified authoritatively on submit. Store starts unpublished.
          </p>
        </div>
      </div>

      <Field
        id="provision-timezone"
        label="Store timezone"
        required
        error={form.formState.errors.timezone?.message}
      >
        <Select id="provision-timezone" className="min-h-11" {...form.register("timezone")}>
          {COMMON_TIMEZONES.map((tz) => (
            <option key={tz} value={tz}>
              {tz}
            </option>
          ))}
        </Select>
      </Field>

      <Checkbox
        id="provision-terms"
        checked={Boolean(watchedTerms)}
        onChange={(event) => {
          clearAttemptKeyOnEdit();
          form.setValue("termsAccepted", event.target.checked, { shouldValidate: true });
        }}
        label="I understand this subdomain is permanent and agree to the terms of service"
        description="OWNER role assignment, trial duration, entitlements, and publication state are controlled strictly by the server."
      />
      {form.formState.errors.termsAccepted ? (
        <FieldError id="provision-terms-error">
          {form.formState.errors.termsAccepted.message}
        </FieldError>
      ) : null}

      <Button type="submit" className="min-h-11 w-full" loading={form.formState.isSubmitting}>
        Create workspace
      </Button>
    </form>
  );
}
