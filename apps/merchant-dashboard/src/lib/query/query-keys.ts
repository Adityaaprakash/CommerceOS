/**
 * Tenant-ready TanStack Query key factory.
 * Every workspace-scoped read lives under `["merchant", "tenant", tenantId, ...]` so Phase 9A.4
 * workspace switches can deterministically cancel and purge prior-tenant caches without touching
 * unrelated global keys, and logout can clear `merchantQueryKeys.all` completely.
 */
export const MERCHANT_TENANT_QUERY_PREFIX = ["merchant", "tenant"] as const;

export const merchantQueryKeys = {
  all: ["merchant"] as const,
  tenantRoot: MERCHANT_TENANT_QUERY_PREFIX,
  auth: {
    all: ["merchant", "auth"] as const,
    session: () => ["merchant", "auth", "session"] as const,
    workspaces: () => ["merchant", "auth", "workspaces"] as const,
  },
  tenant: (tenantId: string) => {
    const scope = [...MERCHANT_TENANT_QUERY_PREFIX, tenantId] as const;
    return {
      all: scope,
      overview: () => [...scope, "overview"] as const,
      orders: () => [...scope, "orders"] as const,
      orderDetail: (orderId: string) => [...scope, "orders", orderId] as const,
      orderCancellations: (orderId: string) =>
        [...scope, "orders", orderId, "cancellations"] as const,
      orderReturns: (orderId: string) => [...scope, "orders", orderId, "returns"] as const,
      orderExchanges: (orderId: string) => [...scope, "orders", orderId, "exchanges"] as const,
      orderRefunds: (orderId: string) => [...scope, "orders", orderId, "refunds"] as const,
      orderCreditNotes: (orderId: string) => [...scope, "orders", orderId, "credit-notes"] as const,
      products: () => [...scope, "products"] as const,
      productDetail: (productId: string) => [...scope, "products", productId] as const,
      collections: () => [...scope, "collections"] as const,
      inventory: () => [...scope, "inventory"] as const,
      inventoryList: () => [...scope, "inventory", "list"] as const,
      inventoryDetail: (inventoryId: string) =>
        [...scope, "inventory", "detail", inventoryId] as const,
      inventoryMovements: (inventoryId: string) =>
        [...scope, "inventory", "detail", inventoryId, "movements"] as const,
      customers: () => [...scope, "customers"] as const,
      customerDetail: (customerId: string) =>
        [...scope, "customers", "detail", customerId] as const,
      customerOrders: (customerId: string) =>
        [...scope, "customers", "detail", customerId, "orders"] as const,
      privacyRequests: () => [...scope, "customers", "privacy-requests"] as const,
      returns: () => [...scope, "returns"] as const,
      returnDetail: (returnId: string) => [...scope, "returns", "detail", returnId] as const,
      exchanges: () => [...scope, "exchanges"] as const,
      stockLocations: () => [...scope, "inventory", "stock-locations"] as const,
      discounts: () => [...scope, "discounts"] as const,
      discountDetail: (couponId: string) => [...scope, "discounts", "detail", couponId] as const,
      analytics: () => [...scope, "analytics"] as const,
      exports: () => [...scope, "exports"] as const,
      settings: () => [...scope, "settings"] as const,
      domains: () => [...scope, "domains"] as const,
      subscription: () => [...scope, "subscription"] as const,
      billingInvoices: () => [...scope, "billing-invoices"] as const,
      payments: () => [...scope, "payments"] as const,
      shipping: () => [...scope, "shipping"] as const,
      staff: () => [...scope, "staff"] as const,
      audit: () => [...scope, "audit"] as const,
      onboarding: () => [...scope, "onboarding"] as const,
      storefrontTheme: () => [...scope, "storefront-theme"] as const,
      storefrontThemeMedia: () => [...scope, "storefront-theme", "media"] as const,
      storefrontThemeHistory: () => [...scope, "storefront-theme", "history"] as const,
      storefrontPages: () => [...scope, "storefront-pages"] as const,
      storefrontPage: (slug: string) => [...scope, "storefront-pages", slug] as const,
      storefrontPageHistory: (slug: string) =>
        [...scope, "storefront-pages", slug, "history"] as const,
    };
  },
} as const;

export function isTenantScopedQueryKey(queryKey: readonly unknown[]): boolean {
  return queryKey[0] === "merchant" && queryKey[1] === "tenant";
}
