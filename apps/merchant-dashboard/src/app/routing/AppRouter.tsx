import { lazy, type ReactNode, Suspense, useMemo } from "react";
import { Navigate, Route, Routes, useNavigate } from "react-router";
import {
  AccessDeniedState,
  AppLoadingState,
  RouteNotFoundState,
} from "../../components/feedback/FoundationStates";
import {
  AccessUnavailablePage,
  ForgotPasswordPage,
  LoginPage,
  MfaChallengePage,
  ResetPasswordPage,
  SessionExpiredPage,
  VerifyEmailPage,
} from "../../features/auth/AuthPages";
import { useMerchantAuth } from "../../features/auth/MerchantAuthContext";
import { RedirectIfAuthenticated, RequireMerchantAuth } from "../../features/auth/RouteGuards";
import { MfaEnrollWizard } from "../../features/mfa/MfaEnrollWizard";
import { createPermissionEvaluator } from "../../features/permissions/permissions";
import { RequireRoutePermission } from "../../features/permissions/PermissionGuards";
import { useMerchantWorkspace } from "../../features/workspace/WorkspaceContext";
import { RequireMerchantWorkspace } from "../../features/workspace/WorkspaceGuards";
import { formatWorkspaceDisplayName } from "../../features/workspace/workspace-routing";
import { OverviewPage, PlaceholderModulePage } from "../../pages/MerchantPages";
import { MerchantShell } from "../layouts/MerchantShell";
import {
  MERCHANT_ACCESS_DENIED_ROUTE,
  MERCHANT_MODULE_ROUTES,
  MERCHANT_PUBLIC_ROUTES,
} from "./routes";

const ProductsListPage = lazy(() =>
  import("../../features/catalog/pages/ProductsListPage").then((m) => ({
    default: m.ProductsListPage,
  })),
);

const ProductEditorPage = lazy(() =>
  import("../../features/catalog/pages/ProductEditorPage").then((m) => ({
    default: m.ProductEditorPage,
  })),
);

const CollectionsPage = lazy(() =>
  import("../../features/catalog/pages/CollectionsPage").then((m) => ({
    default: m.CollectionsPage,
  })),
);

const SizeGuidesPage = lazy(() =>
  import("../../features/catalog/pages/SizeGuidesPage").then((m) => ({
    default: m.SizeGuidesPage,
  })),
);

const InventoryPage = lazy(() =>
  import("../../features/inventory/pages/InventoryPage").then((m) => ({
    default: m.InventoryPage,
  })),
);

const InventoryDetailPage = lazy(() =>
  import("../../features/inventory/pages/InventoryDetailPage").then((m) => ({
    default: m.InventoryDetailPage,
  })),
);

const OrdersPage = lazy(() =>
  import("../../features/orders/pages/OrdersPage").then((m) => ({
    default: m.OrdersPage,
  })),
);

const ReconciliationPage = lazy(() =>
  import("../../features/orders/pages/ReconciliationPage").then((m) => ({
    default: m.ReconciliationPage,
  })),
);

const OrderDetailPage = lazy(() =>
  import("../../features/orders/pages/OrderDetailPage").then((m) => ({
    default: m.OrderDetailPage,
  })),
);

const CustomersPage = lazy(() =>
  import("../../features/customers/pages/CustomersPage").then((m) => ({
    default: m.CustomersPage,
  })),
);

const CustomerDetailPage = lazy(() =>
  import("../../features/customers/pages/CustomerDetailPage").then((m) => ({
    default: m.CustomerDetailPage,
  })),
);

const ReturnsPage = lazy(() =>
  import("../../features/returns/pages/ReturnsPage").then((m) => ({
    default: m.ReturnsPage,
  })),
);

const ReturnDetailPage = lazy(() =>
  import("../../features/returns/pages/ReturnDetailPage").then((m) => ({
    default: m.ReturnDetailPage,
  })),
);

const DiscountsPage = lazy(() =>
  import("../../features/discounts/pages/DiscountsPage").then((m) => ({
    default: m.DiscountsPage,
  })),
);

const CouponDetailPage = lazy(() =>
  import("../../features/discounts/pages/CouponDetailPage").then((m) => ({
    default: m.CouponDetailPage,
  })),
);

const AnalyticsPage = lazy(() =>
  import("../../features/analytics/pages/AnalyticsPage").then((m) => ({
    default: m.AnalyticsPage,
  })),
);

const ExportsPage = lazy(() =>
  import("../../features/exports/pages/ExportsPage").then((m) => ({
    default: m.ExportsPage,
  })),
);

const SettingsPage = lazy(() =>
  import("../../features/settings/pages/SettingsPage").then((m) => ({
    default: m.SettingsPage,
  })),
);

const DomainsPage = lazy(() =>
  import("../../features/domains/pages/DomainsPage").then((m) => ({
    default: m.DomainsPage,
  })),
);

const BillingPage = lazy(() =>
  import("../../features/billing/pages/BillingPage").then((m) => ({
    default: m.BillingPage,
  })),
);

const PaymentsPage = lazy(() =>
  import("../../features/payments/pages/PaymentsPage").then((m) => ({
    default: m.PaymentsPage,
  })),
);

const ShippingPage = lazy(() =>
  import("../../features/shipping/pages/ShippingPage").then((m) => ({
    default: m.ShippingPage,
  })),
);

const StaffPage = lazy(() =>
  import("../../features/staff/pages/StaffPage").then((m) => ({
    default: m.StaffPage,
  })),
);

const AcceptInvitationPage = lazy(() =>
  import("../../features/staff/pages/AcceptInvitationPage").then((m) => ({
    default: m.AcceptInvitationPage,
  })),
);

const AuditLogPage = lazy(() =>
  import("../../features/audit/pages/AuditLogPage").then((m) => ({
    default: m.AuditLogPage,
  })),
);

const OnboardingPage = lazy(() =>
  import("../../features/onboarding/pages/OnboardingPage").then((m) => ({
    default: m.OnboardingPage,
  })),
);

const ThemeEditorPage = lazy(() =>
  import("../../features/storefront/pages/ThemeEditorPage").then((m) => ({
    default: m.ThemeEditorPage,
  })),
);

const PagesEditorPage = lazy(() =>
  import("../../features/storefront/pages/PagesEditorPage").then((m) => ({
    default: m.PagesEditorPage,
  })),
);

const SignupPage = lazy(() =>
  import("../../features/onboarding/pages/SignupPage").then((m) => ({
    default: m.SignupPage,
  })),
);

const ProvisionWorkspacePage = lazy(() =>
  import("../../features/onboarding/pages/ProvisionWorkspacePage").then((m) => ({
    default: m.ProvisionWorkspacePage,
  })),
);

function ProtectedMerchantShell({ children }: { readonly children: ReactNode }) {
  const { identity, logout, isSigningOut, logoutError, clearLogoutError } = useMerchantAuth();
  const {
    status: workspaceStatus,
    workspaces,
    activeWorkspace,
    switchError,
    selectWorkspace,
    clearSwitchError,
  } = useMerchantWorkspace();
  const navigate = useNavigate();

  const evaluator = useMemo(
    () => createPermissionEvaluator(activeWorkspace, workspaceStatus === "ready"),
    [activeWorkspace, workspaceStatus],
  );

  return (
    <RequireMerchantAuth>
      <RequireMerchantWorkspace>
        <MerchantShell
          workspaceLabel={formatWorkspaceDisplayName(activeWorkspace)}
          workspaces={workspaces}
          activeWorkspace={activeWorkspace}
          switchingWorkspace={workspaceStatus === "switching"}
          onSelectWorkspace={(tenantId) => {
            void selectWorkspace(tenantId);
          }}
          switchError={switchError}
          onDismissSwitchError={clearSwitchError}
          displayName={identity?.displayName}
          emailMasked={identity?.emailMasked ?? undefined}
          mfaEnabled={identity?.mfaEnabled}
          signingOut={isSigningOut}
          logoutError={logoutError}
          onDismissLogoutError={clearLogoutError}
          canAccessRoute={(route) => evaluator.canAccessRoute(route.id)}
          onSignOut={() => {
            void logout().then((res) => {
              if (res.ok) {
                navigate(MERCHANT_PUBLIC_ROUTES.login, { replace: true });
              }
            });
          }}
        >
          {children}
        </MerchantShell>
      </RequireMerchantWorkspace>
    </RequireMerchantAuth>
  );
}

export function AppRouter() {
  return (
    <Routes>
      {/* Public merchant authentication & self-service signup routes */}
      <Route
        path={MERCHANT_PUBLIC_ROUTES.signup}
        element={
          <Suspense fallback={<AppLoadingState label="Loading signup…" />}>
            <SignupPage />
          </Suspense>
        }
      />
      <Route
        path={MERCHANT_PUBLIC_ROUTES.signupAlias}
        element={<Navigate to={MERCHANT_PUBLIC_ROUTES.signup} replace />}
      />
      <Route
        path={MERCHANT_PUBLIC_ROUTES.signupProvision}
        element={
          <Suspense fallback={<AppLoadingState label="Loading workspace setup…" />}>
            <ProvisionWorkspacePage />
          </Suspense>
        }
      />
      <Route
        path={MERCHANT_PUBLIC_ROUTES.login}
        element={
          <RedirectIfAuthenticated>
            <LoginPage />
          </RedirectIfAuthenticated>
        }
      />
      <Route path={MERCHANT_PUBLIC_ROUTES.forgotPassword} element={<ForgotPasswordPage />} />
      <Route path={MERCHANT_PUBLIC_ROUTES.resetPassword} element={<ResetPasswordPage />} />
      <Route path={MERCHANT_PUBLIC_ROUTES.resetPasswordAlias} element={<ResetPasswordPage />} />
      <Route path={MERCHANT_PUBLIC_ROUTES.verifyEmail} element={<VerifyEmailPage />} />
      <Route path={MERCHANT_PUBLIC_ROUTES.challenge} element={<MfaChallengePage />} />
      <Route path={MERCHANT_PUBLIC_ROUTES.mfaEnroll} element={<MfaEnrollWizard />} />
      <Route path={MERCHANT_PUBLIC_ROUTES.sessionExpired} element={<SessionExpiredPage />} />
      <Route path={MERCHANT_PUBLIC_ROUTES.accessUnavailable} element={<AccessUnavailablePage />} />

      {/* Protected merchant operational routes */}
      <Route
        path="/"
        element={
          <ProtectedMerchantShell>
            <OverviewPage />
          </ProtectedMerchantShell>
        }
      />
      {MERCHANT_MODULE_ROUTES.filter(
        (r) =>
          r.id !== "overview" &&
          r.id !== "orders" &&
          r.id !== "products" &&
          r.id !== "collections" &&
          r.id !== "size-guides" &&
          r.id !== "inventory" &&
          r.id !== "customers" &&
          r.id !== "returns" &&
          r.id !== "discounts" &&
          r.id !== "analytics" &&
          r.id !== "exports" &&
          r.id !== "settings" &&
          r.id !== "domains" &&
          r.id !== "billing" &&
          r.id !== "payments" &&
          r.id !== "shipping" &&
          r.id !== "staff" &&
          r.id !== "audit" &&
          r.id !== "storefront-theme" &&
          r.id !== "storefront-pages" &&
          r.id !== "onboarding",
      ).map((route) => (
        <Route
          key={route.id}
          path={route.path}
          element={
            <ProtectedMerchantShell>
              <RequireRoutePermission routeId={route.id}>
                <PlaceholderModulePage route={route} />
              </RequireRoutePermission>
            </ProtectedMerchantShell>
          }
        />
      ))}
      <Route
        path="/products"
        element={
          <ProtectedMerchantShell>
            <RequireRoutePermission routeId="products">
              <Suspense fallback={<AppLoadingState label="Loading products…" />}>
                <ProductsListPage />
              </Suspense>
            </RequireRoutePermission>
          </ProtectedMerchantShell>
        }
      />
      <Route
        path="/products/new"
        element={
          <ProtectedMerchantShell>
            <RequireRoutePermission routeId="products">
              <Suspense fallback={<AppLoadingState label="Loading product editor…" />}>
                <ProductEditorPage />
              </Suspense>
            </RequireRoutePermission>
          </ProtectedMerchantShell>
        }
      />
      <Route
        path="/products/:productId"
        element={
          <ProtectedMerchantShell>
            <RequireRoutePermission routeId="products">
              <Suspense fallback={<AppLoadingState label="Loading product editor…" />}>
                <ProductEditorPage />
              </Suspense>
            </RequireRoutePermission>
          </ProtectedMerchantShell>
        }
      />
      <Route
        path="/collections"
        element={
          <ProtectedMerchantShell>
            <RequireRoutePermission routeId="collections">
              <Suspense fallback={<AppLoadingState label="Loading collections…" />}>
                <CollectionsPage />
              </Suspense>
            </RequireRoutePermission>
          </ProtectedMerchantShell>
        }
      />
      <Route
        path="/size-guides"
        element={
          <ProtectedMerchantShell>
            <RequireRoutePermission routeId="size-guides">
              <Suspense fallback={<AppLoadingState label="Loading size guides…" />}>
                <SizeGuidesPage />
              </Suspense>
            </RequireRoutePermission>
          </ProtectedMerchantShell>
        }
      />
      <Route
        path="/orders"
        element={
          <ProtectedMerchantShell>
            <RequireRoutePermission routeId="orders">
              <Suspense fallback={<AppLoadingState label="Loading orders…" />}>
                <OrdersPage />
              </Suspense>
            </RequireRoutePermission>
          </ProtectedMerchantShell>
        }
      />
      <Route
        path="/orders/reconciliation"
        element={
          <ProtectedMerchantShell>
            <RequireRoutePermission routeId="orders">
              <Suspense fallback={<AppLoadingState label="Loading reconciliation…" />}>
                <ReconciliationPage />
              </Suspense>
            </RequireRoutePermission>
          </ProtectedMerchantShell>
        }
      />
      <Route
        path="/orders/:orderId"
        element={
          <ProtectedMerchantShell>
            <RequireRoutePermission routeId="orders">
              <Suspense fallback={<AppLoadingState label="Loading order details…" />}>
                <OrderDetailPage />
              </Suspense>
            </RequireRoutePermission>
          </ProtectedMerchantShell>
        }
      />
      <Route
        path="/customers"
        element={
          <ProtectedMerchantShell>
            <RequireRoutePermission routeId="customers">
              <Suspense fallback={<AppLoadingState label="Loading customers…" />}>
                <CustomersPage />
              </Suspense>
            </RequireRoutePermission>
          </ProtectedMerchantShell>
        }
      />
      <Route
        path="/customers/:customerId"
        element={
          <ProtectedMerchantShell>
            <RequireRoutePermission routeId="customers">
              <Suspense fallback={<AppLoadingState label="Loading customer details…" />}>
                <CustomerDetailPage />
              </Suspense>
            </RequireRoutePermission>
          </ProtectedMerchantShell>
        }
      />
      <Route
        path="/returns"
        element={
          <ProtectedMerchantShell>
            <RequireRoutePermission routeId="returns">
              <Suspense fallback={<AppLoadingState label="Loading returns…" />}>
                <ReturnsPage />
              </Suspense>
            </RequireRoutePermission>
          </ProtectedMerchantShell>
        }
      />
      <Route
        path="/returns/:returnId"
        element={
          <ProtectedMerchantShell>
            <RequireRoutePermission routeId="returns">
              <Suspense fallback={<AppLoadingState label="Loading return details…" />}>
                <ReturnDetailPage />
              </Suspense>
            </RequireRoutePermission>
          </ProtectedMerchantShell>
        }
      />
      <Route
        path="/discounts"
        element={
          <ProtectedMerchantShell>
            <RequireRoutePermission routeId="discounts">
              <Suspense fallback={<AppLoadingState label="Loading discounts…" />}>
                <DiscountsPage />
              </Suspense>
            </RequireRoutePermission>
          </ProtectedMerchantShell>
        }
      />
      <Route
        path="/discounts/:couponId"
        element={
          <ProtectedMerchantShell>
            <RequireRoutePermission routeId="discounts">
              <Suspense fallback={<AppLoadingState label="Loading coupon details…" />}>
                <CouponDetailPage />
              </Suspense>
            </RequireRoutePermission>
          </ProtectedMerchantShell>
        }
      />
      <Route
        path="/analytics"
        element={
          <ProtectedMerchantShell>
            <RequireRoutePermission routeId="analytics">
              <Suspense fallback={<AppLoadingState label="Loading analytics…" />}>
                <AnalyticsPage />
              </Suspense>
            </RequireRoutePermission>
          </ProtectedMerchantShell>
        }
      />
      <Route
        path="/exports"
        element={
          <ProtectedMerchantShell>
            <RequireRoutePermission routeId="exports">
              <Suspense fallback={<AppLoadingState label="Loading exports…" />}>
                <ExportsPage />
              </Suspense>
            </RequireRoutePermission>
          </ProtectedMerchantShell>
        }
      />
      <Route
        path="/settings"
        element={
          <ProtectedMerchantShell>
            <RequireRoutePermission routeId="settings">
              <Suspense fallback={<AppLoadingState label="Loading settings…" />}>
                <SettingsPage />
              </Suspense>
            </RequireRoutePermission>
          </ProtectedMerchantShell>
        }
      />
      <Route
        path="/domains"
        element={
          <ProtectedMerchantShell>
            <RequireRoutePermission routeId="domains">
              <Suspense fallback={<AppLoadingState label="Loading domains…" />}>
                <DomainsPage />
              </Suspense>
            </RequireRoutePermission>
          </ProtectedMerchantShell>
        }
      />
      <Route path="/merchant/domains" element={<Navigate to="/domains" replace />} />
      <Route
        path="/billing"
        element={
          <ProtectedMerchantShell>
            <RequireRoutePermission routeId="billing">
              <Suspense fallback={<AppLoadingState label="Loading billing…" />}>
                <BillingPage />
              </Suspense>
            </RequireRoutePermission>
          </ProtectedMerchantShell>
        }
      />
      <Route path="/merchant/subscription" element={<Navigate to="/billing" replace />} />
      <Route
        path="/payments"
        element={
          <ProtectedMerchantShell>
            <RequireRoutePermission routeId="payments">
              <Suspense fallback={<AppLoadingState label="Loading payments…" />}>
                <PaymentsPage />
              </Suspense>
            </RequireRoutePermission>
          </ProtectedMerchantShell>
        }
      />
      <Route
        path="/shipping"
        element={
          <ProtectedMerchantShell>
            <RequireRoutePermission routeId="shipping">
              <Suspense fallback={<AppLoadingState label="Loading shipping…" />}>
                <ShippingPage />
              </Suspense>
            </RequireRoutePermission>
          </ProtectedMerchantShell>
        }
      />
      <Route
        path="/staff"
        element={
          <ProtectedMerchantShell>
            <RequireRoutePermission routeId="staff">
              <Suspense fallback={<AppLoadingState label="Loading staff…" />}>
                <StaffPage />
              </Suspense>
            </RequireRoutePermission>
          </ProtectedMerchantShell>
        }
      />
      <Route
        path="/staff/invitations/accept"
        element={
          <RequireMerchantAuth>
            <Suspense fallback={<AppLoadingState label="Loading invitation…" />}>
              <AcceptInvitationPage />
            </Suspense>
          </RequireMerchantAuth>
        }
      />
      <Route
        path="/audit"
        element={
          <ProtectedMerchantShell>
            <RequireRoutePermission routeId="audit">
              <Suspense fallback={<AppLoadingState label="Loading audit log…" />}>
                <AuditLogPage />
              </Suspense>
            </RequireRoutePermission>
          </ProtectedMerchantShell>
        }
      />
      <Route
        path="/storefront/theme"
        element={
          <ProtectedMerchantShell>
            <RequireRoutePermission routeId="storefront-theme">
              <Suspense fallback={<AppLoadingState label="Loading theme editor…" />}>
                <ThemeEditorPage />
              </Suspense>
            </RequireRoutePermission>
          </ProtectedMerchantShell>
        }
      />
      <Route
        path="/storefront/pages"
        element={
          <ProtectedMerchantShell>
            <RequireRoutePermission routeId="storefront-pages">
              <Suspense fallback={<AppLoadingState label="Loading pages editor…" />}>
                <PagesEditorPage />
              </Suspense>
            </RequireRoutePermission>
          </ProtectedMerchantShell>
        }
      />
      <Route
        path="/onboarding"
        element={
          <ProtectedMerchantShell>
            <RequireRoutePermission routeId="onboarding">
              <Suspense fallback={<AppLoadingState label="Loading onboarding checklist…" />}>
                <OnboardingPage />
              </Suspense>
            </RequireRoutePermission>
          </ProtectedMerchantShell>
        }
      />
      <Route
        path="/inventory"
        element={
          <ProtectedMerchantShell>
            <RequireRoutePermission routeId="inventory">
              <Suspense fallback={<AppLoadingState label="Loading inventory…" />}>
                <InventoryPage />
              </Suspense>
            </RequireRoutePermission>
          </ProtectedMerchantShell>
        }
      />
      <Route
        path="/inventory/:inventoryId"
        element={
          <ProtectedMerchantShell>
            <RequireRoutePermission routeId="inventory">
              <Suspense fallback={<AppLoadingState label="Loading inventory details…" />}>
                <InventoryDetailPage />
              </Suspense>
            </RequireRoutePermission>
          </ProtectedMerchantShell>
        }
      />
      <Route
        path={MERCHANT_ACCESS_DENIED_ROUTE}
        element={
          <ProtectedMerchantShell>
            <AccessDeniedState />
          </ProtectedMerchantShell>
        }
      />
      <Route
        path="*"
        element={
          <ProtectedMerchantShell>
            <RouteNotFoundState />
          </ProtectedMerchantShell>
        }
      />
    </Routes>
  );
}
