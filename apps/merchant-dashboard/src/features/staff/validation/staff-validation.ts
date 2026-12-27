import type {
  GrantableExtraPermission,
  InvitationStatus,
  MembershipStatus,
  SystemRole,
  WorkspacePermission,
} from "@commerceos/api-client";

export const SYSTEM_ROLE_OPTIONS: readonly {
  readonly value: SystemRole;
  readonly label: string;
  readonly summary: string;
  readonly mfaRequired: boolean;
}[] = [
  {
    value: "OWNER",
    label: "Owner",
    summary: "Full workspace, settings, tax, gateways, billing, staff, and audit access.",
    mfaRequired: true,
  },
  {
    value: "MANAGER",
    label: "Manager",
    summary: "Catalog, inventory, orders, fulfilment, customers, coupons, and scoped audit.",
    mfaRequired: false,
  },
  {
    value: "CATALOG",
    label: "Catalog",
    summary: "Read and manage products, collections, size guides, variants, and media.",
    mfaRequired: false,
  },
  {
    value: "FULFILMENT",
    label: "Fulfilment",
    summary: "View fulfilment queues, adjust fulfilment stock, pack, ship, and inspect returns.",
    mfaRequired: false,
  },
  {
    value: "FINANCE",
    label: "Finance",
    summary: "View orders, initiate refunds, run finance exports, and view scoped audit.",
    mfaRequired: true,
  },
];

export const GRANTABLE_EXTRA_OPTIONS: readonly {
  readonly value: GrantableExtraPermission;
  readonly label: string;
  readonly description: string;
  readonly triggersMfa: boolean;
}[] = [
  {
    value: "REFUND_INITIATE",
    label: "Refund initiation",
    description: "Allows initiating customer refunds (requires mandatory MFA).",
    triggersMfa: true,
  },
  {
    value: "FINANCE_EXPORT",
    label: "Finance exports & analytics",
    description:
      "Allows analytics views, COD reconciliation, and CSV exports (requires mandatory MFA).",
    triggersMfa: true,
  },
  {
    value: "THEME_PUBLISH",
    label: "Theme publishing",
    description: "Allows storefront theme draft publication (when Phase 10B is enabled).",
    triggersMfa: false,
  },
];

export const PERMISSION_GROUPS: readonly {
  readonly title: string;
  readonly permissions: readonly WorkspacePermission[];
}[] = [
  {
    title: "Administration & security",
    permissions: [
      "STORE_SETTINGS_MANAGE",
      "TAX_MANAGE",
      "INTEGRATIONS_MANAGE",
      "BILLING_MANAGE",
      "STAFF_ADMIN",
      "AUDIT_VIEW_FULL",
      "AUDIT_VIEW_SCOPED",
    ],
  },
  {
    title: "Catalog & storefront",
    permissions: ["CATALOG_READ", "CATALOG_WRITE", "THEME_PUBLISH", "COUPON_MANAGE"],
  },
  {
    title: "Operations & fulfilment",
    permissions: [
      "INVENTORY_MANAGE",
      "INVENTORY_FULFILMENT_ADJUST",
      "ORDER_VIEW",
      "ORDER_FULFILMENT_VIEW",
      "ORDER_FULFIL_SHIP",
      "ORDER_CANCEL_APPROVE",
    ],
  },
  {
    title: "Customers & finance",
    permissions: ["CUSTOMER_VIEW", "PRIVACY_MANAGE", "REFUND_INITIATE", "FINANCE_EXPORT"],
  },
];

const EMAIL_PATTERN = /^[^\s@]+@[^\s@]+\.[^\s@]+$/;

export function validateInvitationEmail(raw: string): string | null {
  const trimmed = raw.trim().toLowerCase();
  if (!trimmed) return "Email address is required.";
  if (trimmed.length > 320 || !EMAIL_PATTERN.test(trimmed)) {
    return "Enter a valid work email address.";
  }
  return null;
}

export function roleRequiresMfa(
  role: SystemRole,
  extraPermissions: readonly GrantableExtraPermission[],
): boolean {
  if (role === "OWNER" || role === "FINANCE") return true;
  if (role === "MANAGER") {
    return (
      extraPermissions.includes("REFUND_INITIATE") || extraPermissions.includes("FINANCE_EXPORT")
    );
  }
  return false;
}

export function formatRoleLabel(role?: SystemRole): string {
  return SYSTEM_ROLE_OPTIONS.find((item) => item.value === role)?.label ?? role ?? "Unknown";
}

export function formatMembershipStatus(status?: MembershipStatus): {
  readonly label: string;
  readonly tone: "success" | "warning" | "neutral";
} {
  switch (status) {
    case "ACTIVE":
      return { label: "Active", tone: "success" };
    case "SUSPENDED":
      return { label: "Suspended", tone: "warning" };
    case "REVOKED":
      return { label: "Revoked", tone: "neutral" };
    default:
      return { label: status ?? "Unknown", tone: "neutral" };
  }
}

export function formatInvitationStatus(status?: InvitationStatus): {
  readonly label: string;
  readonly tone: "info" | "success" | "warning" | "neutral";
} {
  switch (status) {
    case "PENDING":
      return { label: "Pending", tone: "info" };
    case "ACCEPTED":
      return { label: "Accepted", tone: "success" };
    case "EXPIRED":
      return { label: "Expired", tone: "warning" };
    case "REVOKED":
      return { label: "Revoked", tone: "neutral" };
    default:
      return { label: status ?? "Unknown", tone: "neutral" };
  }
}

export function formatIstTimestamp(iso?: string): string {
  if (!iso) return "—";
  const parsed = new Date(iso);
  if (Number.isNaN(parsed.getTime())) return "—";
  return `${new Intl.DateTimeFormat("en-IN", {
    day: "2-digit",
    month: "short",
    year: "numeric",
    hour: "2-digit",
    minute: "2-digit",
    hour12: false,
    timeZone: "Asia/Kolkata",
  }).format(parsed)} IST`;
}

export function hasControlCharacters(value: string): boolean {
  for (let i = 0; i < value.length; i += 1) {
    const code = value.charCodeAt(i);
    if (code < 32 || code === 127) return true;
  }
  return false;
}
