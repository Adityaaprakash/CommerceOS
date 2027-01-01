import type {
  MerchantWorkspaceSummary,
  SystemRole,
  WorkspacePermission,
} from "@commerceos/api-client";

export interface RoutePermissionRule {
  readonly anyOf?: readonly WorkspacePermission[];
  readonly allOf?: readonly WorkspacePermission[];
  readonly ownerOnly?: boolean;
}

/**
 * Authoritative frontend route-visibility mapping aligned directly with backend service checks
 * (`MerchantAnalyticsQueryService`, `MerchantExportService`, `MerchantShippingConnectionService`,
 * `MerchantPaymentConnectionService`, `MerchantOrderQueryService`, `OrderReturnService`,
 * `MerchantCustomerDirectoryService`, `CouponService`, `InventoryQueryService`,
 * `TenantSettingsService`, `StaffAdministrationService`, and `PermissionPolicy`).
 *
 * NOTE: Hiding navigation is strictly UX guidance; the backend remains the sole authority.
 */
export const MERCHANT_ROUTE_PERMISSIONS: Readonly<Record<string, RoutePermissionRule>> = {
  overview: {},
  orders: { anyOf: ["ORDER_VIEW", "ORDER_FULFILMENT_VIEW"] },
  products: { anyOf: ["CATALOG_READ"] },
  collections: { anyOf: ["CATALOG_READ"] },
  "size-guides": { anyOf: ["CATALOG_READ"] },
  inventory: { anyOf: ["INVENTORY_MANAGE", "INVENTORY_FULFILMENT_ADJUST"] },
  customers: { anyOf: ["CUSTOMER_VIEW"] },
  returns: {
    anyOf: ["ORDER_VIEW", "ORDER_FULFILMENT_VIEW", "ORDER_CANCEL_APPROVE", "REFUND_INITIATE"],
  },
  discounts: { anyOf: ["COUPON_MANAGE"] },
  analytics: { anyOf: ["FINANCE_EXPORT"] },
  exports: { anyOf: ["FINANCE_EXPORT"] },
  settings: { anyOf: ["STORE_SETTINGS_MANAGE", "TAX_MANAGE", "THEME_PUBLISH"] },
  domains: { anyOf: ["STORE_SETTINGS_MANAGE"], ownerOnly: true },
  billing: { anyOf: ["BILLING_MANAGE"], ownerOnly: true },
  payments: { anyOf: ["INTEGRATIONS_MANAGE", "REFUND_INITIATE", "FINANCE_EXPORT"] },
  shipping: { anyOf: ["INTEGRATIONS_MANAGE", "INVENTORY_MANAGE"] },
  staff: { anyOf: ["STAFF_ADMIN"], ownerOnly: true },
  audit: { anyOf: ["AUDIT_VIEW_FULL", "AUDIT_VIEW_SCOPED"] },
  "storefront-theme": { anyOf: ["THEME_PUBLISH"] },
  "storefront-pages": { anyOf: ["THEME_PUBLISH"] },
  onboarding: { anyOf: ["STORE_SETTINGS_MANAGE"], ownerOnly: true },
};

export interface WorkspacePermissionEvaluator {
  readonly ready: boolean;
  readonly role: SystemRole | null;
  readonly permissions: ReadonlySet<WorkspacePermission>;
  readonly isOwner: boolean;
  hasPermission(permission: WorkspacePermission): boolean;
  hasAnyPermission(permissions: readonly WorkspacePermission[]): boolean;
  hasAllPermissions(permissions: readonly WorkspacePermission[]): boolean;
  canAccessRoute(routeId: string): boolean;
}

export function createPermissionEvaluator(
  workspace: MerchantWorkspaceSummary | null,
  ready: boolean,
): WorkspacePermissionEvaluator {
  const perms = new Set<WorkspacePermission>(
    ready && workspace?.effectivePermissions ? workspace.effectivePermissions : [],
  );
  const role: SystemRole | null = ready && workspace?.systemRole ? workspace.systemRole : null;
  const isOwner = ready && role === "OWNER";

  const hasPermission = (permission: WorkspacePermission) => ready && perms.has(permission);
  const hasAnyPermission = (required: readonly WorkspacePermission[]) =>
    ready && required.some((perm) => perms.has(perm));
  const hasAllPermissions = (required: readonly WorkspacePermission[]) =>
    ready && required.every((perm) => perms.has(perm));

  const canAccessRoute = (routeId: string) => {
    if (!ready || !workspace) {
      return false;
    }
    const rule = MERCHANT_ROUTE_PERMISSIONS[routeId];
    if (!rule) {
      return false;
    }
    if (rule.ownerOnly && !isOwner) {
      return false;
    }
    if (rule.anyOf && rule.anyOf.length > 0 && !hasAnyPermission(rule.anyOf)) {
      return false;
    }
    if (rule.allOf && rule.allOf.length > 0 && !hasAllPermissions(rule.allOf)) {
      return false;
    }
    return true;
  };

  return {
    ready,
    role,
    permissions: perms,
    isOwner,
    hasPermission,
    hasAnyPermission,
    hasAllPermissions,
    canAccessRoute,
  };
}
