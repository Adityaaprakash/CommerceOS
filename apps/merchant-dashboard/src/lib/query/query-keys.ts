/**
 * Tenant-ready TanStack Query key factory.
 * Every workspace-scoped read lives under `["merchant", "tenant", tenantId, ...]` so Phase 9A.4
 * workspace switches can deterministically cancel and purge prior-tenant caches without touching
 * unrelated global keys, and logout can clear `merchantQueryKeys.all` completely.
 */
export const merchantQueryKeys = {
  all: ["merchant"] as const,
  auth: {
    all: ["merchant", "auth"] as const,
    session: () => ["merchant", "auth", "session"] as const,
    workspaces: () => ["merchant", "auth", "workspaces"] as const,
  },
  tenant: (tenantId: string) => {
    const scope = ["merchant", "tenant", tenantId] as const;
    return {
      all: scope,
      overview: () => [...scope, "overview"] as const,
      orders: () => [...scope, "orders"] as const,
      orderDetail: (orderId: string) => [...scope, "orders", orderId] as const,
      products: () => [...scope, "products"] as const,
      productDetail: (productId: string) => [...scope, "products", productId] as const,
      collections: () => [...scope, "collections"] as const,
      inventory: () => [...scope, "inventory"] as const,
      customers: () => [...scope, "customers"] as const,
      returns: () => [...scope, "returns"] as const,
      discounts: () => [...scope, "discounts"] as const,
      analytics: () => [...scope, "analytics"] as const,
      exports: () => [...scope, "exports"] as const,
      settings: () => [...scope, "settings"] as const,
      payments: () => [...scope, "payments"] as const,
      shipping: () => [...scope, "shipping"] as const,
      staff: () => [...scope, "staff"] as const,
      audit: () => [...scope, "audit"] as const,
    };
  },
} as const;
