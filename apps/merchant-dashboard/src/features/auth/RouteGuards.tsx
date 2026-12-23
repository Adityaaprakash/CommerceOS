import { type ReactNode } from "react";
import { Navigate, useLocation, useSearchParams } from "react-router";
import { Alert, Button, LoadingIndicator } from "@commerceos/ui";
import { MERCHANT_PUBLIC_ROUTES } from "../../app/routing/routes";
import { AuthLayout } from "./AuthLayout";
import { useMerchantAuth } from "./MerchantAuthContext";
import { buildLoginRedirectUrl, sanitizeReturnPath } from "./auth-validation";

export function RequireMerchantAuth({ children }: { readonly children: ReactNode }) {
  const { status, accessError, refreshSession } = useMerchantAuth();
  const location = useLocation();

  if (status === "initializing") {
    return (
      <AuthLayout title="Checking session" description="Verifying your merchant access securely.">
        <div className="flex justify-center py-6">
          <LoadingIndicator label="Verifying merchant session…" />
        </div>
      </AuthLayout>
    );
  }

  if (status === "access_unavailable") {
    return (
      <AuthLayout
        title="Workspace temporarily unavailable"
        description="We could not verify your session right now. Your browser was not redirected to avoid a sign-in loop."
      >
        <div className="space-y-4">
          <Alert tone="warning" title="Connection or service issue">
            {accessError?.detail ||
              "The authentication service could not be reached. Please try again shortly."}
          </Alert>
          <Button className="w-full" onClick={() => void refreshSession()}>
            Retry session check
          </Button>
        </div>
      </AuthLayout>
    );
  }

  if (status === "challenge_required") {
    return <Navigate to={MERCHANT_PUBLIC_ROUTES.challenge} replace />;
  }

  if (status === "mfa_enrollment_required") {
    return <Navigate to={MERCHANT_PUBLIC_ROUTES.mfaEnroll} replace />;
  }

  if (status === "session_expired") {
    return (
      <Navigate to={buildLoginRedirectUrl(location.pathname, location.search, "expired")} replace />
    );
  }

  if (status === "anonymous") {
    return <Navigate to={buildLoginRedirectUrl(location.pathname, location.search)} replace />;
  }

  return <>{children}</>;
}

export function RedirectIfAuthenticated({ children }: { readonly children: ReactNode }) {
  const { status } = useMerchantAuth();
  const [searchParams] = useSearchParams();

  if (status === "challenge_required") {
    return <Navigate to={MERCHANT_PUBLIC_ROUTES.challenge} replace />;
  }

  if (status === "mfa_enrollment_required") {
    return <Navigate to={MERCHANT_PUBLIC_ROUTES.mfaEnroll} replace />;
  }

  if (status === "authenticated") {
    const safeNext = sanitizeReturnPath(searchParams.get("next"), "/");
    return <Navigate to={safeNext} replace />;
  }

  return <>{children}</>;
}
