import { Route, Routes } from "react-router";
import { AppShell, Badge } from "@commerceos/ui";
import { Store } from "lucide-react";
import { AccessDeniedState, RouteNotFoundState } from "../../components/feedback/FoundationStates";
import { OverviewPage, PlaceholderModulePage } from "../../pages/MerchantPages";
import { FoundationAuthPlaceholderPage } from "../../pages/FoundationAuthPlaceholderPage";
import {
  MERCHANT_ACCESS_DENIED_ROUTE,
  MERCHANT_MODULE_ROUTES,
  MERCHANT_PUBLIC_ROUTES,
} from "./routes";

function TemporaryFoundationLayout({ children }: { readonly children: React.ReactNode }) {
  return (
    <AppShell
      brandName="CommerceOS Merchant"
      environmentLabel="Phase 9A.1 Foundation"
      headerAction={
        <Badge tone="neutral">
          <Store className="h-3.5 w-3.5" aria-hidden="true" />
          Merchant Workspace
        </Badge>
      }
    >
      {children}
    </AppShell>
  );
}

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

      {/* Authenticated route structure (shell delivered in 9A.2, guards in 9A.3) */}
      <Route
        path="/"
        element={
          <TemporaryFoundationLayout>
            <OverviewPage />
          </TemporaryFoundationLayout>
        }
      />
      {MERCHANT_MODULE_ROUTES.filter((r) => r.id !== "overview").map((route) => (
        <Route
          key={route.id}
          path={route.path}
          element={
            <TemporaryFoundationLayout>
              <PlaceholderModulePage route={route} />
            </TemporaryFoundationLayout>
          }
        />
      ))}
      <Route
        path={MERCHANT_ACCESS_DENIED_ROUTE}
        element={
          <TemporaryFoundationLayout>
            <AccessDeniedState />
          </TemporaryFoundationLayout>
        }
      />
      <Route
        path="*"
        element={
          <TemporaryFoundationLayout>
            <RouteNotFoundState />
          </TemporaryFoundationLayout>
        }
      />
    </Routes>
  );
}
