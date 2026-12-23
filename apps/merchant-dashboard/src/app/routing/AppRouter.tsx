import { Route, Routes } from "react-router";
import { AccessDeniedState, RouteNotFoundState } from "../../components/feedback/FoundationStates";
import { MerchantShell } from "../layouts/MerchantShell";
import { OverviewPage, PlaceholderModulePage } from "../../pages/MerchantPages";
import { FoundationAuthPlaceholderPage } from "../../pages/FoundationAuthPlaceholderPage";
import {
  MERCHANT_ACCESS_DENIED_ROUTE,
  MERCHANT_MODULE_ROUTES,
  MERCHANT_PUBLIC_ROUTES,
} from "./routes";

export function AppRouter() {
  return (
    <Routes>
      {/* Public authentication route entries (forms delivered in 9A.3) */}
      <Route
        path={MERCHANT_PUBLIC_ROUTES.login}
        element={
          <FoundationAuthPlaceholderPage
            title="Merchant sign in"
            description="Authentication screen entry point reserved for Phase 9A.3."
          />
        }
      />
      <Route
        path={MERCHANT_PUBLIC_ROUTES.forgotPassword}
        element={
          <FoundationAuthPlaceholderPage
            title="Password recovery"
            description="Password reset request screen reserved for Phase 9A.3."
          />
        }
      />
      <Route
        path={MERCHANT_PUBLIC_ROUTES.resetPassword}
        element={
          <FoundationAuthPlaceholderPage
            title="Reset password"
            description="Password reset completion screen reserved for Phase 9A.3."
          />
        }
      />
      <Route
        path={MERCHANT_PUBLIC_ROUTES.resetPasswordAlias}
        element={
          <FoundationAuthPlaceholderPage
            title="Reset password"
            description="Password reset completion screen reserved for Phase 9A.3."
          />
        }
      />
      <Route
        path={MERCHANT_PUBLIC_ROUTES.verifyEmail}
        element={
          <FoundationAuthPlaceholderPage
            title="Verify email"
            description="Email verification screen reserved for Phase 9A.3."
          />
        }
      />
      <Route
        path={MERCHANT_PUBLIC_ROUTES.challenge}
        element={
          <FoundationAuthPlaceholderPage
            title="Verification challenge"
            description="MFA challenge verification screen reserved for Phase 9A.3."
          />
        }
      />
      <Route
        path={MERCHANT_PUBLIC_ROUTES.mfaEnroll}
        element={
          <FoundationAuthPlaceholderPage
            title="MFA enrollment required"
            description="Mandatory MFA enrollment gate reserved for Phase 9A.3 / 9A.5."
          />
        }
      />
      <Route
        path={MERCHANT_PUBLIC_ROUTES.sessionExpired}
        element={
          <FoundationAuthPlaceholderPage
            title="Session expired"
            description="Your session has ended. Sign-in recovery is delivered in Phase 9A.3."
          />
        }
      />
      <Route
        path={MERCHANT_PUBLIC_ROUTES.accessUnavailable}
        element={
          <FoundationAuthPlaceholderPage
            title="Access unavailable"
            description="Workspace access recovery is delivered in Phase 9A.3."
          />
        }
      />

      {/* Operational dashboard shell routes (guards delivered in 9A.3) */}
      <Route
        path="/"
        element={
          <MerchantShell>
            <OverviewPage />
          </MerchantShell>
        }
      />
      {MERCHANT_MODULE_ROUTES.filter((r) => r.id !== "overview").map((route) => (
        <Route
          key={route.id}
          path={route.path}
          element={
            <MerchantShell>
              <PlaceholderModulePage route={route} />
            </MerchantShell>
          }
        />
      ))}
      <Route
        path={MERCHANT_ACCESS_DENIED_ROUTE}
        element={
          <MerchantShell>
            <AccessDeniedState />
          </MerchantShell>
        }
      />
      <Route
        path="*"
        element={
          <MerchantShell>
            <RouteNotFoundState />
          </MerchantShell>
        }
      />
    </Routes>
  );
}
