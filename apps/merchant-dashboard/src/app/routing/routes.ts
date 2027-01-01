export type MerchantNavGroupId = "overview" | "commerce" | "insights" | "administration";

export interface MerchantModuleRoute {
  readonly id: string;
  readonly label: string;
  readonly path: string;
  readonly group: MerchantNavGroupId;
  readonly phase: string;
  readonly description: string;
}

export const MERCHANT_PUBLIC_ROUTES = {
  login: "/auth/login",
  signup: "/signup",
  signupAlias: "/auth/signup",
  signupProvision: "/signup/provision",
  forgotPassword: "/auth/forgot-password",
  resetPassword: "/auth/reset-password",
  resetPasswordAlias: "/auth/password/reset",
  verifyEmail: "/auth/verify-email",
  challenge: "/auth/challenge",
  mfaEnroll: "/auth/mfa-enroll",
  sessionExpired: "/auth/session-expired",
  accessUnavailable: "/auth/access-unavailable",
} as const;

export const MERCHANT_ACCESS_DENIED_ROUTE = "/access-denied" as const;

export const MERCHANT_MODULE_ROUTES: readonly MerchantModuleRoute[] = [
  {
    id: "overview",
    label: "Overview",
    path: "/",
    group: "overview",
    phase: "9A / 9F",
    description: "Workspace entry point and operational module directory.",
  },
  {
    id: "orders",
    label: "Orders",
    path: "/orders",
    group: "commerce",
    phase: "9D",
    description: "Order queue, fulfilment timelines, dispatch invoices, and COD reconciliation.",
  },
  {
    id: "products",
    label: "Products",
    path: "/products",
    group: "commerce",
    phase: "9B",
    description: "Product catalog, variants, size guides, add-ons, and media scanning.",
  },
  {
    id: "collections",
    label: "Collections",
    path: "/collections",
    group: "commerce",
    phase: "9B",
    description: "Manually curated storefront collections and publication.",
  },
  {
    id: "size-guides",
    label: "Size guides",
    path: "/size-guides",
    group: "commerce",
    phase: "9B",
    description: "Reusable domain-neutral measurement templates and cm/in previews.",
  },
  {
    id: "inventory",
    label: "Inventory",
    path: "/inventory",
    group: "commerce",
    phase: "9C",
    description: "Stock balances, commitments, adjustments, and movement ledger.",
  },
  {
    id: "customers",
    label: "Customers",
    path: "/customers",
    group: "commerce",
    phase: "9E",
    description: "Customer directory and DPDP privacy request handling.",
  },
  {
    id: "returns",
    label: "Returns",
    path: "/returns",
    group: "commerce",
    phase: "9E",
    description: "Return inspection, restocking, refunds, and credit notes.",
  },
  {
    id: "discounts",
    label: "Discounts",
    path: "/discounts",
    group: "commerce",
    phase: "9E",
    description: "Coupon creation, eligibility rules, and usage tracking.",
  },
  {
    id: "analytics",
    label: "Analytics",
    path: "/analytics",
    group: "insights",
    phase: "9F",
    description: "Revenue, order, and refund rollups with accessible tabular fallbacks.",
  },
  {
    id: "exports",
    label: "Exports",
    path: "/exports",
    group: "insights",
    phase: "9F",
    description: "Asynchronous formula-safe CSV exports and signed downloads.",
  },
  {
    id: "settings",
    label: "Settings",
    path: "/settings",
    group: "administration",
    phase: "9G",
    description: "Store details, GST configuration, tax rules, and shipping zones.",
  },
  {
    id: "domains",
    label: "Domains",
    path: "/domains",
    group: "administration",
    phase: "10C",
    description:
      "Permanent platform subdomain, custom domain DNS verification, TLS readiness, and ADR-012 recovery.",
  },
  {
    id: "billing",
    label: "Billing",
    path: "/billing",
    group: "administration",
    phase: "10D",
    description:
      "SaaS subscription status, server-controlled plans, mandate recovery, and immutable billing invoices.",
  },
  {
    id: "payments",
    label: "Payments",
    path: "/payments",
    group: "administration",
    phase: "9G",
    description: "Merchant-owned payment gateway credentials and connection testing.",
  },
  {
    id: "shipping",
    label: "Shipping",
    path: "/shipping",
    group: "administration",
    phase: "9G",
    description: "Courier adapter settings and serviceability rules.",
  },
  {
    id: "staff",
    label: "Staff",
    path: "/staff",
    group: "administration",
    phase: "9G",
    description: "Team invitations, fixed roles, and scoped extra permissions.",
  },
  {
    id: "audit",
    label: "Audit",
    path: "/audit",
    group: "administration",
    phase: "9G",
    description: "Immutable security and operational audit log viewer.",
  },
  {
    id: "storefront-theme",
    label: "Theme",
    path: "/storefront/theme",
    group: "administration",
    phase: "10B",
    description: "Constrained storefront branding, typography, and WCAG 2.2 AA contrast drafts.",
  },
  {
    id: "storefront-pages",
    label: "Pages",
    path: "/storefront/pages",
    group: "administration",
    phase: "10B",
    description: "Storefront page drafts, SEO metadata, and structured section management.",
  },
  {
    id: "onboarding",
    label: "Onboarding",
    path: "/onboarding",
    group: "administration",
    phase: "9G",
    description: "Pre-launch readiness checklist and isolated TEST checkout verification.",
  },
] as const;

export const MERCHANT_NAV_GROUPS: readonly {
  readonly id: MerchantNavGroupId;
  readonly label: string;
}[] = [
  { id: "overview", label: "Overview" },
  { id: "commerce", label: "Commerce" },
  { id: "insights", label: "Insights" },
  { id: "administration", label: "Administration" },
] as const;
